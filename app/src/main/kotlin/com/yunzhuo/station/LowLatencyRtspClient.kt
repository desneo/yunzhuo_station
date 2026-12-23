package com.yunzhuo.station

import android.util.Log
import com.yunzhuo.station.protocol.RtpVideoDepacketizer
import com.yunzhuo.station.protocol.RtspSdpParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 零缓冲轻量 RTSP 客户端（纯标准 Socket / DatagramSocket）：
 * - 支持自动（优先 UDP、无包或 461 时无缝回退 TCP Interleaved）、强制 UDP、强制 TCP 三种传输策略
 * - 完整处理 OPTIONS / DESCRIBE / SETUP / PLAY / 定时保活 / TEARDOWN 及 Basic/Digest 鉴权
 * - 收到 RTP 包后直接喂入 RtpVideoDepacketizer，无多余抖动队列
 */
class LowLatencyRtspClient(
    private val rtspUrl: String,
    private val transportMode: ConfigStore.RtspTransport,
    private val listener: Listener,
) {
    interface Listener {
        fun onVideoTrackReady(track: RtspSdpParser.VideoTrackInfo, activeTransport: String)
        fun onAccessUnit(au: RtpVideoDepacketizer.AccessUnit)
        fun onDisconnected(reason: String)
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var tcpSocket: Socket? = null
    @Volatile
    private var udpRtpSocket: DatagramSocket? = null
    @Volatile
    private var udpRtcpSocket: DatagramSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ runSession() }, "ll-rtsp-client").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeSockets()
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runSession() {
        var useTcp = (transportMode == ConfigStore.RtspTransport.TCP)
        var triedFallback = false

        while (running.get()) {
            try {
                val outcome = executeSingleSession(useTcp)
                if (outcome == SessionOutcome.FALLBACK_TO_TCP &&
                    transportMode == ConfigStore.RtspTransport.AUTO &&
                    !useTcp &&
                    !triedFallback &&
                    running.get()
                ) {
                    Log.w(TAG, "UDP 未收到 RTP 数据或服务端不支持，自动回退 TCP Interleaved")
                    useTcp = true
                    triedFallback = true
                    continue
                }
                if (running.get()) {
                    listener.onDisconnected(
                        if (outcome == SessionOutcome.EOF) "RTSP 视频流中断" else "RTSP 会话结束"
                    )
                }
                return
            } catch (e: Throwable) {
                closeSockets()
                if (!running.get()) return
                Log.w(TAG, "RTSP 会话异常 (useTcp=$useTcp): ${e.message}")
                if (transportMode == ConfigStore.RtspTransport.AUTO && !useTcp && !triedFallback && e is FallbackToTcpException) {
                    useTcp = true
                    triedFallback = true
                    continue
                }
                listener.onDisconnected("RTSP 连接失败(${e.message ?: "网络异常"})")
                return
            }
        }
    }

    private enum class SessionOutcome {
        NORMAL_STOP,
        EOF,
        FALLBACK_TO_TCP,
    }

    private class FallbackToTcpException(msg: String) : IOException(msg)

    private fun executeSingleSession(useTcp: Boolean): SessionOutcome {
        val parsed = RtspSdpParser.parseUrl(rtspUrl)
        val sock = Socket()
        tcpSocket = sock
        sock.tcpNoDelay = true
        sock.receiveBufferSize = 512 * 1024
        sock.connect(InetSocketAddress(parsed.host, parsed.port), CONNECT_TIMEOUT_MS)
        sock.soTimeout = CONTROL_TIMEOUT_MS

        val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 65536))
        val output = sock.getOutputStream()
        var cseq = 1
        var authHeader: String? = null
        var sessionId: String? = null
        var keepAliveIntervalMs = 25_000L

        try {
            // 1. OPTIONS
            val optResp = sendRequest(output, input, "OPTIONS", parsed.cleanUrl, cseq++, emptyMap())
            val supportsGetParameter = optResp.headers["public"]?.contains("GET_PARAMETER", ignoreCase = true) == true

            // 2. DESCRIBE（含 401 Basic/Digest 自动鉴权重试）
            var descResp = sendRequest(
                output,
                input,
                "DESCRIBE",
                parsed.cleanUrl,
                cseq++,
                mapOf("Accept" to "application/sdp"),
            )
            if (descResp.statusCode == 401) {
                val challenge = descResp.headers["www-authenticate"]
                authHeader = RtspSdpParser.buildAuthorizationHeader(
                    method = "DESCRIBE",
                    uri = parsed.cleanUrl,
                    username = parsed.username,
                    password = parsed.password,
                    wwwAuthenticate = challenge,
                ) ?: throw IOException("RTSP 需要鉴权")
                descResp = sendRequest(
                    output,
                    input,
                    "DESCRIBE",
                    parsed.cleanUrl,
                    cseq++,
                    mapOf("Accept" to "application/sdp", "Authorization" to authHeader),
                )
            }
            if (descResp.statusCode != 200) {
                throw IOException("DESCRIBE 失败 HTTP/RTSP ${descResp.statusCode}")
            }

            val contentBase = descResp.headers["content-base"]
                ?: descResp.headers["content-location"]
                ?: parsed.cleanUrl
            val track = RtspSdpParser.parseVideoTrack(descResp.body, contentBase)
                ?: throw IOException("SDP 中未找到 H.264/H.265 视频轨")
            Log.i(TAG, "SDP 解析成功: codec=${track.codec.label}, pt=${track.payloadType}, ctrl=${track.controlUrl}, csd=${track.csdUnits.size}")

            // 3. SETUP
            var rtpChannel = 0
            val setupHeaders = linkedMapOf<String, String>()
            authHeader?.let {
                val setupAuth = RtspSdpParser.buildAuthorizationHeader(
                    "SETUP",
                    track.controlUrl,
                    parsed.username,
                    parsed.password,
                    descResp.headers["www-authenticate"],
                )
                setupHeaders["Authorization"] = setupAuth ?: it
            }

            if (useTcp) {
                setupHeaders["Transport"] = "RTP/AVP/TCP;unicast;interleaved=0-1"
            } else {
                val (rtpSock, rtcpSock) = bindUdpPair()
                udpRtpSocket = rtpSock
                udpRtcpSocket = rtcpSock
                val rtpPort = rtpSock.localPort
                val rtcpPort = rtcpSock.localPort
                setupHeaders["Transport"] = "RTP/AVP/UDP;unicast;client_port=$rtpPort-$rtcpPort"
            }

            val setupResp = sendRequest(output, input, "SETUP", track.controlUrl, cseq++, setupHeaders)
            if (setupResp.statusCode == 461 && !useTcp) {
                throw FallbackToTcpException("服务端不支持 UDP 传输 (461)")
            }
            if (setupResp.statusCode != 200) {
                throw IOException("SETUP 失败 (${setupResp.statusCode})")
            }

            val sessionInfo = RtspSdpParser.parseSessionHeader(setupResp.headers["session"])
            sessionId = sessionInfo?.sessionId
            keepAliveIntervalMs = ((sessionInfo?.timeoutSec ?: 60) * 500L).coerceIn(15_000L, 30_000L)

            val respTransport = setupResp.headers["transport"]
            val serverPorts = if (!useTcp) RtspSdpParser.parseServerPorts(respTransport) else null
            if (useTcp) {
                rtpChannel = RtspSdpParser.parseInterleavedChannels(respTransport)?.first ?: 0
            }

            // 4. PLAY
            val playHeaders = linkedMapOf("Range" to "npt=0.000-")
            sessionId?.let { playHeaders["Session"] = it }
            authHeader?.let { playHeaders["Authorization"] = it }
            val playResp = sendRequest(output, input, "PLAY", parsed.cleanUrl, cseq++, playHeaders)
            if (playResp.statusCode != 200) {
                throw IOException("PLAY 失败 (${playResp.statusCode})")
            }

            // UDP 模式下发一个空打洞包，确保路由器/图传允许服务端回传 RTP
            if (!useTcp && serverPorts != null) {
                runCatching {
                    val serverAddr = InetAddress.getByName(parsed.host)
                    val punch = byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x00)
                    udpRtpSocket?.send(DatagramPacket(punch, punch.size, serverAddr, serverPorts.first))
                }
            }

            val activeTransportLabel = if (useTcp) "TCP" else "UDP"
            val depacketizer = RtpVideoDepacketizer(
                codec = track.codec,
                expectedPayloadType = track.payloadType,
                clockRate = track.clockRate,
            )
            listener.onVideoTrackReady(track, activeTransportLabel)

            // 5. 零缓冲实时收包循环
            val outcome = if (useTcp) {
                receiveTcpLoop(
                    input = input,
                    output = output,
                    rtpChannel = rtpChannel,
                    depacketizer = depacketizer,
                    cleanUrl = parsed.cleanUrl,
                    sessionId = sessionId,
                    supportsGetParameter = supportsGetParameter,
                    keepAliveIntervalMs = keepAliveIntervalMs,
                    nextCseq = cseq,
                )
            } else {
                receiveUdpLoop(
                    rtpSock = udpRtpSocket!!,
                    tcpOutput = output,
                    tcpInput = input,
                    depacketizer = depacketizer,
                    cleanUrl = parsed.cleanUrl,
                    sessionId = sessionId,
                    supportsGetParameter = supportsGetParameter,
                    keepAliveIntervalMs = keepAliveIntervalMs,
                    nextCseq = cseq,
                )
            }

            // 尽力发送 TEARDOWN 释放导引头会话资源
            runCatching {
                val tdHeaders = if (sessionId != null) mapOf("Session" to sessionId) else emptyMap()
                writeRequestOnly(output, "TEARDOWN", parsed.cleanUrl, cseq + 999, tdHeaders)
            }
            return outcome
        } finally {
            closeSockets()
        }
    }

    private fun receiveUdpLoop(
        rtpSock: DatagramSocket,
        tcpOutput: OutputStream,
        tcpInput: DataInputStream,
        depacketizer: RtpVideoDepacketizer,
        cleanUrl: String,
        sessionId: String?,
        supportsGetParameter: Boolean,
        keepAliveIntervalMs: Long,
        nextCseq: Int,
    ): SessionOutcome {
        val buf = ByteArray(65536)
        val packet = DatagramPacket(buf, buf.size)
        rtpSock.soTimeout = UDP_FIRST_PACKET_TIMEOUT_MS
        var gotFirstPacket = false
        var lastPacketMs = System.currentTimeMillis()
        var lastKeepAliveMs = lastPacketMs
        var cseq = nextCseq

        while (running.get()) {
            try {
                packet.length = buf.size
                rtpSock.receive(packet)
                val nowNs = System.nanoTime()
                val nowMs = System.currentTimeMillis()
                if (!gotFirstPacket) {
                    gotFirstPacket = true
                    rtpSock.soTimeout = 1500
                    Log.i(TAG, "UDP 首包已到达 (${packet.length}B)")
                }
                lastPacketMs = nowMs
                depacketizer.pushRtpPacket(buf, packet.length, nowNs) { au ->
                    listener.onAccessUnit(au)
                }

                if (nowMs - lastKeepAliveMs >= keepAliveIntervalMs) {
                    lastKeepAliveMs = nowMs
                    val method = if (supportsGetParameter) "GET_PARAMETER" else "OPTIONS"
                    val headers = if (sessionId != null) mapOf("Session" to sessionId) else emptyMap()
                    runCatching {
                        sendRequest(tcpOutput, tcpInput, method, cleanUrl, cseq++, headers)
                    }
                }
            } catch (_: SocketTimeoutException) {
                if (!running.get()) return SessionOutcome.NORMAL_STOP
                if (!gotFirstPacket) {
                    return SessionOutcome.FALLBACK_TO_TCP
                }
                if (System.currentTimeMillis() - lastPacketMs >= STREAM_STALL_TIMEOUT_MS) {
                    return SessionOutcome.EOF
                }
            }
        }
        return SessionOutcome.NORMAL_STOP
    }

    private fun receiveTcpLoop(
        input: DataInputStream,
        output: OutputStream,
        rtpChannel: Int,
        depacketizer: RtpVideoDepacketizer,
        cleanUrl: String,
        sessionId: String?,
        supportsGetParameter: Boolean,
        keepAliveIntervalMs: Long,
        nextCseq: Int,
    ): SessionOutcome {
        tcpSocket?.soTimeout = STREAM_STALL_TIMEOUT_MS.toInt()
        var payloadBuf = ByteArray(65536)
        var lastKeepAliveMs = System.currentTimeMillis()
        var cseq = nextCseq

        while (running.get()) {
            val first = input.read()
            if (first < 0) return SessionOutcome.EOF

            if (first == 0x24) {
                // RTP/RTCP Interleaved 二进制帧: '$' + 1B channel + 2B length + payload
                val channel = input.readUnsignedByte()
                val frameLen = input.readUnsignedShort()
                if (frameLen > payloadBuf.size) {
                    payloadBuf = ByteArray(frameLen)
                }
                input.readFully(payloadBuf, 0, frameLen)
                if (channel == rtpChannel) {
                    depacketizer.pushRtpPacket(payloadBuf, frameLen, System.nanoTime()) { au ->
                        listener.onAccessUnit(au)
                    }
                }
            } else if (first == 'R'.code) {
                // 吞掉异步返回的 RTSP 保活响应（RTSP/1.0 200 OK ...）
                readRtspResponseWithFirstByte(input, first)
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastKeepAliveMs >= keepAliveIntervalMs) {
                lastKeepAliveMs = nowMs
                val method = if (supportsGetParameter) "GET_PARAMETER" else "OPTIONS"
                val headers = if (sessionId != null) mapOf("Session" to sessionId) else emptyMap()
                runCatching { writeRequestOnly(output, method, cleanUrl, cseq++, headers) }
            }
        }
        return SessionOutcome.NORMAL_STOP
    }

    private fun bindUdpPair(): Pair<DatagramSocket, DatagramSocket> {
        for (attempt in 0 until 20) {
            val basePort = 32000 + ((System.nanoTime().toInt() and 0x3FFE) + attempt * 2) % 20000
            val evenPort = basePort and 0xFFFE
            var rtp: DatagramSocket? = null
            var rtcp: DatagramSocket? = null
            try {
                rtp = DatagramSocket(evenPort).apply {
                    receiveBufferSize = UDP_SO_RCVBUF
                }
                rtcp = DatagramSocket(evenPort + 1)
                return rtp to rtcp
            } catch (_: Throwable) {
                runCatching { rtp?.close() }
                runCatching { rtcp?.close() }
            }
        }
        val rtp = DatagramSocket(0).apply { receiveBufferSize = UDP_SO_RCVBUF }
        val rtcp = DatagramSocket(0)
        return rtp to rtcp
    }

    private fun writeRequestOnly(
        output: OutputStream,
        method: String,
        uri: String,
        cseq: Int,
        headers: Map<String, String>,
    ) {
        val sb = StringBuilder()
        sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(cseq).append("\r\n")
        sb.append("User-Agent: YunzhuoStation/1.0\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun sendRequest(
        output: OutputStream,
        input: DataInputStream,
        method: String,
        uri: String,
        cseq: Int,
        headers: Map<String, String>,
    ): RtspSdpParser.RtspResponse {
        writeRequestOnly(output, method, uri, cseq, headers)
        return readRtspResponse(input)
    }

    private fun readRtspResponse(input: DataInputStream): RtspSdpParser.RtspResponse {
        while (true) {
            val first = input.read()
            if (first < 0) throw EOFException("RTSP 服务端关闭连接")
            if (first == 0x24) {
                // PLAY 之后若混入二进制帧，跳过后再读 RTSP 响应
                input.readUnsignedByte()
                val len = input.readUnsignedShort()
                input.skipBytes(len)
                continue
            }
            if (first == '\r'.code || first == '\n'.code) continue
            return readRtspResponseWithFirstByte(input, first)
        }
    }

    private fun readRtspResponseWithFirstByte(input: DataInputStream, firstByte: Int): RtspSdpParser.RtspResponse {
        val headerOut = ByteArrayOutputStream(512)
        headerOut.write(firstByte)
        var state = 0
        while (headerOut.size() < 16384) {
            val b = input.read()
            if (b < 0) throw EOFException("读取 RTSP 响应头中断")
            headerOut.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        val headerText = headerOut.toString(Charsets.ISO_8859_1.name())
        val parsedHeader = RtspSdpParser.parseResponseHeaderBlock(headerText)
        val contentLength = parsedHeader.headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
        val body = if (contentLength > 0) {
            val bodyBytes = ByteArray(contentLength)
            input.readFully(bodyBytes)
            String(bodyBytes, Charsets.UTF_8)
        } else {
            ""
        }
        return parsedHeader.copy(body = body)
    }

    private fun closeSockets() {
        runCatching { tcpSocket?.close() }
        runCatching { udpRtpSocket?.close() }
        runCatching { udpRtcpSocket?.close() }
        tcpSocket = null
        udpRtpSocket = null
        udpRtcpSocket = null
    }

    companion object {
        private const val TAG = "LowLatencyRtsp"
        private const val CONNECT_TIMEOUT_MS = 4000
        private const val CONTROL_TIMEOUT_MS = 4000
        private const val UDP_FIRST_PACKET_TIMEOUT_MS = 2500
        private const val STREAM_STALL_TIMEOUT_MS = 5000L
        private const val UDP_SO_RCVBUF = 512 * 1024
    }
}
