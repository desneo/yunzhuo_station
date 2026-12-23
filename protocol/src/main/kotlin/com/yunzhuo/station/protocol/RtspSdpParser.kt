package com.yunzhuo.station.protocol

import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * RTSP/SDP 协议解析与鉴权工具（纯 JVM 实现，无 Android 依赖）。
 * 支持 H.265 (HEVC) 与 H.264 (AVC) 单视频轨解析、Basic/Digest 鉴权与 Session 保活参数提取。
 */
object RtspSdpParser {

    enum class VideoCodecType(val mimeType: String, val label: String) {
        H264("video/avc", "H264"),
        H265("video/hevc", "H265"),
    }

    data class RtspUrl(
        val raw: String,
        val cleanUrl: String,
        val host: String,
        val port: Int,
        val path: String,
        val username: String?,
        val password: String?,
    )

    data class RtspResponse(
        val statusCode: Int,
        val reason: String,
        val headers: Map<String, String>,
        val body: String,
    )

    data class VideoTrackInfo(
        val codec: VideoCodecType,
        val payloadType: Int,
        val clockRate: Int,
        val controlUrl: String,
        val csdUnits: List<ByteArray>,
    )

    data class SessionInfo(
        val sessionId: String,
        val timeoutSec: Int,
    )

    private val ANNEX_B_START_CODE = byteArrayOf(0, 0, 0, 1)

    fun parseUrl(rawUrl: String): RtspUrl {
        val trimmed = rawUrl.trim()
        require(trimmed.startsWith("rtsp://", ignoreCase = true)) { "仅支持 rtsp:// 地址: $rawUrl" }
        val withoutScheme = trimmed.substring(7)
        val slashIdx = withoutScheme.indexOf('/')
        val authority = if (slashIdx >= 0) withoutScheme.substring(0, slashIdx) else withoutScheme
        val path = if (slashIdx >= 0) withoutScheme.substring(slashIdx) else "/"

        val atIdx = authority.lastIndexOf('@')
        val userInfo = if (atIdx >= 0) authority.substring(0, atIdx) else null
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority

        val username: String?
        val password: String?
        if (userInfo != null) {
            val colonIdx = userInfo.indexOf(':')
            if (colonIdx >= 0) {
                username = userInfo.substring(0, colonIdx)
                password = userInfo.substring(colonIdx + 1)
            } else {
                username = userInfo
                password = ""
            }
        } else {
            username = null
            password = null
        }

        val colonPortIdx = hostPort.lastIndexOf(':')
        val host: String
        val port: Int
        if (colonPortIdx > 0 && !hostPort.endsWith("]")) {
            host = hostPort.substring(0, colonPortIdx)
            port = hostPort.substring(colonPortIdx + 1).toIntOrNull()?.coerceIn(1, 65535) ?: 554
        } else {
            host = hostPort
            port = 554
        }
        require(host.isNotBlank()) { "RTSP 主机地址为空: $rawUrl" }

        val cleanUrl = "rtsp://$host:$port$path"
        return RtspUrl(
            raw = trimmed,
            cleanUrl = cleanUrl,
            host = host,
            port = port,
            path = path,
            username = username,
            password = password,
        )
    }

    /**
     * 解析 RTSP 响应头文本（不含 body，body 由调用方按 Content-Length 读入）。
     */
    fun parseResponseHeaderBlock(headerBlock: String, body: String = ""): RtspResponse {
        val lines = headerBlock.split("\r\n", "\n").filter { it.isNotBlank() }
        require(lines.isNotEmpty()) { "空的 RTSP 响应" }
        val statusLine = lines.first().trim()
        val parts = statusLine.split(" ", limit = 3)
        require(parts.size >= 2 && parts[0].startsWith("RTSP/", ignoreCase = true)) {
            "非法 RTSP 状态行: $statusLine"
        }
        val code = parts[1].toIntOrNull() ?: error("非法 RTSP 状态码: $statusLine")
        val reason = if (parts.size >= 3) parts[2] else ""
        val headers = linkedMapOf<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                val key = lines[i].substring(0, idx).trim().lowercase(Locale.US)
                val value = lines[i].substring(idx + 1).trim()
                headers[key] = value
            }
        }
        return RtspResponse(statusCode = code, reason = reason, headers = headers, body = body)
    }

    fun parseSessionHeader(rawHeader: String?): SessionInfo? {
        if (rawHeader.isNullOrBlank()) return null
        val parts = rawHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val sessionId = parts[0]
        var timeoutSec = 60
        for (i in 1 until parts.size) {
            val kv = parts[i].split('=', limit = 2)
            if (kv.size == 2 && kv[0].trim().equals("timeout", ignoreCase = true)) {
                timeoutSec = kv[1].trim().toIntOrNull()?.coerceIn(10, 300) ?: 60
            }
        }
        return SessionInfo(sessionId = sessionId, timeoutSec = timeoutSec)
    }

    fun parseServerPorts(transportHeader: String?): Pair<Int, Int>? {
        if (transportHeader.isNullOrBlank()) return null
        val match = Regex("""server_port\s*=\s*(\d+)(?:-(\d+))?""", RegexOption.IGNORE_CASE)
            .find(transportHeader) ?: return null
        val rtpPort = match.groupValues[1].toIntOrNull() ?: return null
        val rtcpPort = match.groupValues[2].toIntOrNull() ?: (rtpPort + 1)
        return rtpPort to rtcpPort
    }

    fun parseInterleavedChannels(transportHeader: String?): Pair<Int, Int>? {
        if (transportHeader.isNullOrBlank()) return null
        val match = Regex("""interleaved\s*=\s*(\d+)(?:-(\d+))?""", RegexOption.IGNORE_CASE)
            .find(transportHeader) ?: return null
        val rtpCh = match.groupValues[1].toIntOrNull() ?: return null
        val rtcpCh = match.groupValues[2].toIntOrNull() ?: (rtpCh + 1)
        return rtpCh to rtcpCh
    }

    fun buildAuthorizationHeader(
        method: String,
        uri: String,
        username: String?,
        password: String?,
        wwwAuthenticate: String?,
    ): String? {
        if (username.isNullOrEmpty() || wwwAuthenticate.isNullOrBlank()) return null
        val pass = password ?: ""
        val trimmed = wwwAuthenticate.trim()
        return when {
            trimmed.startsWith("Digest", ignoreCase = true) -> {
                val realm = extractQuotedOrToken(trimmed, "realm") ?: return null
                val nonce = extractQuotedOrToken(trimmed, "nonce") ?: return null
                val ha1 = md5Hex("$username:$realm:$pass")
                val ha2 = md5Hex("$method:$uri")
                val response = md5Hex("$ha1:$nonce:$ha2")
                "Digest username=\"$username\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$response\""
            }
            trimmed.startsWith("Basic", ignoreCase = true) -> {
                val encoded = Base64.getEncoder().encodeToString("$username:$pass".toByteArray(Charsets.UTF_8))
                "Basic $encoded"
            }
            else -> null
        }
    }

    /**
     * 解析 SDP 并提取第一条受支持的视频轨（H.265 或 H.264），自动忽略音频轨。
     */
    fun parseVideoTrack(sdp: String, baseUrl: String): VideoTrackInfo? {
        val lines = sdp.split("\r\n", "\n").map { it.trim() }.filter { it.isNotEmpty() }
        var inVideoSection = false
        var videoControl: String? = null
        val rtpmaps = linkedMapOf<Int, Pair<VideoCodecType, Int>>()
        val fmtpMap = linkedMapOf<Int, String>()
        val mediaFormats = mutableListOf<Int>()

        for (line in lines) {
            if (line.startsWith("m=")) {
                if (inVideoSection && rtpmaps.isNotEmpty()) break
                inVideoSection = line.startsWith("m=video ", ignoreCase = true)
                if (inVideoSection) {
                    val tokens = line.substring(2).split(Regex("\\s+"))
                    for (i in 3 until tokens.size) {
                        tokens[i].toIntOrNull()?.let { mediaFormats += it }
                    }
                }
                continue
            }
            if (!inVideoSection) continue

            when {
                line.startsWith("a=control:", ignoreCase = true) -> {
                    videoControl = line.substringAfter(':').trim()
                }
                line.startsWith("a=rtpmap:", ignoreCase = true) -> {
                    val payload = line.substringAfter(':').trim()
                    val sp = payload.indexOf(' ')
                    if (sp > 0) {
                        val pt = payload.substring(0, sp).toIntOrNull()
                        val codecPart = payload.substring(sp + 1).trim()
                        val encClock = codecPart.split('/')
                        val enc = encClock[0].uppercase(Locale.US)
                        val clock = encClock.getOrNull(1)?.toIntOrNull() ?: 90000
                        val codec = when (enc) {
                            "H265", "HEVC" -> VideoCodecType.H265
                            "H264", "AVC" -> VideoCodecType.H264
                            else -> null
                        }
                        if (pt != null && codec != null) {
                            rtpmaps[pt] = codec to clock
                        }
                    }
                }
                line.startsWith("a=fmtp:", ignoreCase = true) -> {
                    val payload = line.substringAfter(':').trim()
                    val sp = payload.indexOf(' ')
                    if (sp > 0) {
                        val pt = payload.substring(0, sp).toIntOrNull()
                        if (pt != null) {
                            fmtpMap[pt] = payload.substring(sp + 1).trim()
                        }
                    }
                }
            }
        }

        val selectedPt = mediaFormats.firstOrNull { rtpmaps.containsKey(it) }
            ?: rtpmaps.keys.firstOrNull()
            ?: return null
        val (codec, clockRate) = rtpmaps[selectedPt] ?: return null
        val controlUrl = resolveControlUrl(baseUrl, videoControl)
        val csdUnits = extractCsdUnits(codec, fmtpMap[selectedPt])

        return VideoTrackInfo(
            codec = codec,
            payloadType = selectedPt,
            clockRate = clockRate,
            controlUrl = controlUrl,
            csdUnits = csdUnits,
        )
    }

    fun resolveControlUrl(baseUrl: String, controlAttr: String?): String {
        val attr = controlAttr?.trim().orEmpty()
        if (attr.isEmpty() || attr == "*") return baseUrl
        if (attr.startsWith("rtsp://", ignoreCase = true)) return attr
        val queryIdx = baseUrl.indexOf('?')
        val baseWithoutQuery = if (queryIdx >= 0) baseUrl.substring(0, queryIdx) else baseUrl
        if (attr.startsWith("/")) {
            val schemeEnd = baseWithoutQuery.indexOf("://")
            val hostEnd = baseWithoutQuery.indexOf('/', schemeEnd + 3)
            val origin = if (hostEnd >= 0) baseWithoutQuery.substring(0, hostEnd) else baseWithoutQuery
            return origin + attr
        }
        val normalizedBase = if (baseWithoutQuery.endsWith("/")) baseWithoutQuery else "$baseWithoutQuery/"
        return normalizedBase + attr
    }

    private fun extractCsdUnits(codec: VideoCodecType, fmtp: String?): List<ByteArray> {
        if (fmtp.isNullOrBlank()) return emptyList()
        val params = linkedMapOf<String, String>()
        for (segment in fmtp.split(';')) {
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                params[trimmed.substring(0, eq).trim().lowercase(Locale.US)] =
                    trimmed.substring(eq + 1).trim()
            }
        }
        val units = mutableListOf<ByteArray>()
        when (codec) {
            VideoCodecType.H265 -> {
                // HEVC 必须按 VPS -> SPS -> PPS 顺序喂给 MediaCodec csd-0
                listOf("sprop-vps", "sprop-sps", "sprop-pps").forEach { key ->
                    params[key]?.split(',')?.forEach { b64 ->
                        decodeBase64Nal(b64)?.let { units += it }
                    }
                }
            }
            VideoCodecType.H264 -> {
                params["sprop-parameter-sets"]?.split(',')?.forEach { b64 ->
                    decodeBase64Nal(b64)?.let { units += it }
                }
            }
        }
        return units
    }

    private fun decodeBase64Nal(rawB64: String): ByteArray? {
        val clean = rawB64.trim()
        if (clean.isEmpty()) return null
        val decoded = runCatching { Base64.getDecoder().decode(clean) }.getOrNull() ?: return null
        if (decoded.isEmpty()) return null
        return ByteArray(ANNEX_B_START_CODE.size + decoded.size).also { out ->
            ANNEX_B_START_CODE.copyInto(out, 0)
            decoded.copyInto(out, ANNEX_B_START_CODE.size)
        }
    }

    private fun extractQuotedOrToken(header: String, key: String): String? {
        val regex = Regex("""$key\s*=\s*(?:"([^"]*)"|([^,\s]+))""", RegexOption.IGNORE_CASE)
        val match = regex.find(header) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }.takeIf { it.isNotEmpty() }
    }

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }
}
