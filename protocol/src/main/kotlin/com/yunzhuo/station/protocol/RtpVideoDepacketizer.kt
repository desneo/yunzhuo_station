package com.yunzhuo.station.protocol

import java.io.ByteArrayOutputStream

/**
 * 零缓冲低延迟 RTP 视频拆包器（纯 JVM 实现）：
 * - 支持 H.265 / HEVC（RFC 7798：单 NAL / AP / FU）与 H.264 / AVC（RFC 6184：单 NAL / STAP-A / FU-A）
 * - 不引入乱序重排等待窗口，按 RTP Marker bit 或时间戳变化即时输出完整 Annex-B Access Unit
 * - 分片中途发生序列号断裂时立即丢弃当前残缺帧，防止脏数据阻塞硬解
 */
class RtpVideoDepacketizer(
    val codec: RtspSdpParser.VideoCodecType,
    val expectedPayloadType: Int = -1,
    val clockRate: Int = 90000,
) {
    data class AccessUnit(
        val data: ByteArray,
        val presentationTimeUs: Long,
        val isKeyFrame: Boolean,
        val hasParameterSets: Boolean,
        val arrivalNanoTime: Long,
    )

    private val auBuffer = ByteArrayOutputStream(65536)
    private var auTimestamp: Long = -1L
    private var auArrivalNs: Long = 0L
    private var auIsKeyFrame = false
    private var auHasParamSets = false
    private var auCorrupted = false

    private val fuBuffer = ByteArrayOutputStream(65536)
    private var fuInProgress = false
    private var fuLastSeq = -1
    private var fuNalType = -1

    private var baseRtpTimestamp: Long = -1L
    private var lastRawRtpTimestamp: Long = -1L
    private var unwrappedRtpTimestamp: Long = 0L

    private var latestVps: ByteArray? = null
    private var latestSps: ByteArray? = null
    private var latestPps: ByteArray? = null

    var droppedIncompleteFrames: Long = 0L
        private set

    fun latestParameterSets(): List<ByteArray> = buildList {
        if (codec == RtspSdpParser.VideoCodecType.H265) {
            latestVps?.let { add(it) }
        }
        latestSps?.let { add(it) }
        latestPps?.let { add(it) }
    }

    fun reset() {
        auBuffer.reset()
        auTimestamp = -1L
        auArrivalNs = 0L
        auIsKeyFrame = false
        auHasParamSets = false
        auCorrupted = false
        fuBuffer.reset()
        fuInProgress = false
        fuLastSeq = -1
        fuNalType = -1
    }

    fun pushRtpPacket(
        packet: ByteArray,
        length: Int = packet.size,
        arrivalNanoTime: Long = System.nanoTime(),
    ): List<AccessUnit> {
        val result = mutableListOf<AccessUnit>()
        pushRtpPacket(packet, length, arrivalNanoTime) { result += it }
        return result
    }

    fun pushRtpPacket(
        packet: ByteArray,
        length: Int = packet.size,
        arrivalNanoTime: Long = System.nanoTime(),
        onAccessUnit: (AccessUnit) -> Unit,
    ) {
        if (length < 12 || length > packet.size) return
        val b0 = packet[0].toInt() and 0xFF
        val version = (b0 ushr 6) and 0x03
        if (version != 2) return

        val hasPadding = (b0 and 0x20) != 0
        val hasExtension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F

        val b1 = packet[1].toInt() and 0xFF
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7F
        if (expectedPayloadType >= 0 && payloadType != expectedPayloadType) return

        val seq = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        val rtpTimestamp = (
            ((packet[4].toLong() and 0xFF) shl 24) or
                ((packet[5].toLong() and 0xFF) shl 16) or
                ((packet[6].toLong() and 0xFF) shl 8) or
                (packet[7].toLong() and 0xFF)
            )

        var offset = 12 + csrcCount * 4
        if (offset >= length) return
        if (hasExtension) {
            if (offset + 4 > length) return
            val extWords = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
            offset += 4 + extWords * 4
            if (offset >= length) return
        }
        var end = length
        if (hasPadding) {
            val padLen = packet[length - 1].toInt() and 0xFF
            if (padLen <= 0 || end - padLen <= offset) return
            end -= padLen
        }

        // 时间戳切换到新帧时，先吐出上一帧（兼容部分不置位 Marker bit 的推流端）
        if (auTimestamp != -1L && rtpTimestamp != auTimestamp) {
            if (fuInProgress) {
                abortFragment()
            }
            flushCurrentAccessUnit(onAccessUnit)
        }
        if (auTimestamp == -1L) {
            auTimestamp = rtpTimestamp
            auArrivalNs = arrivalNanoTime
        } else {
            // 记录本帧最后一个包到达时间，确保后续解码延迟统计反映真实首末包到屏耗时
            auArrivalNs = arrivalNanoTime
        }

        when (codec) {
            RtspSdpParser.VideoCodecType.H265 -> processHevcPayload(packet, offset, end, seq)
            RtspSdpParser.VideoCodecType.H264 -> processAvcPayload(packet, offset, end, seq)
        }

        if (marker) {
            if (fuInProgress) {
                abortFragment()
            }
            flushCurrentAccessUnit(onAccessUnit)
        }
    }

    private fun processHevcPayload(buf: ByteArray, offset: Int, end: Int, seq: Int) {
        val payloadLen = end - offset
        if (payloadLen < 2) return
        val h0 = buf[offset].toInt() and 0xFF
        val h1 = buf[offset + 1].toInt() and 0xFF
        val nalType = (h0 ushr 1) and 0x3F

        when {
            nalType in 0..47 -> {
                if (fuInProgress) abortFragment()
                appendCompleteNal(buf, offset, payloadLen, nalType)
            }
            nalType == 48 -> {
                // RFC 7798 AP（聚合包）
                if (fuInProgress) abortFragment()
                var pos = offset + 2
                while (pos + 2 <= end) {
                    val naluSize = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                    pos += 2
                    if (naluSize <= 0 || pos + naluSize > end) break
                    val innerType = (buf[pos].toInt() ushr 1) and 0x3F
                    appendCompleteNal(buf, pos, naluSize, innerType)
                    pos += naluSize
                }
            }
            nalType == 49 -> {
                // RFC 7798 FU（分片单元）
                if (payloadLen < 3) return
                val fuHeader = buf[offset + 2].toInt() and 0xFF
                val startBit = (fuHeader and 0x80) != 0
                val endBit = (fuHeader and 0x40) != 0
                val origType = fuHeader and 0x3F

                if (startBit) {
                    fuBuffer.reset()
                    fuBuffer.write(START_CODE)
                    val reconstructedH0 = (h0 and 0x81) or (origType shl 1)
                    fuBuffer.write(reconstructedH0)
                    fuBuffer.write(h1)
                    fuBuffer.write(buf, offset + 3, payloadLen - 3)
                    fuInProgress = true
                    fuLastSeq = seq
                    fuNalType = origType
                } else {
                    if (!fuInProgress || !isNextSeq(fuLastSeq, seq)) {
                        abortFragment()
                        return
                    }
                    fuBuffer.write(buf, offset + 3, payloadLen - 3)
                    fuLastSeq = seq
                }

                if (endBit && fuInProgress) {
                    val bytes = fuBuffer.toByteArray()
                    auBuffer.write(bytes)
                    recordNalMetadata(fuNalType, bytes)
                    fuBuffer.reset()
                    fuInProgress = false
                }
            }
        }
    }

    private fun processAvcPayload(buf: ByteArray, offset: Int, end: Int, seq: Int) {
        val payloadLen = end - offset
        if (payloadLen < 1) return
        val indicator = buf[offset].toInt() and 0xFF
        val nalType = indicator and 0x1F

        when {
            nalType in 1..23 -> {
                if (fuInProgress) abortFragment()
                appendCompleteNal(buf, offset, payloadLen, nalType)
            }
            nalType == 24 -> {
                // RFC 6184 STAP-A（聚合包）
                if (fuInProgress) abortFragment()
                var pos = offset + 1
                while (pos + 2 <= end) {
                    val naluSize = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                    pos += 2
                    if (naluSize <= 0 || pos + naluSize > end) break
                    val innerType = buf[pos].toInt() and 0x1F
                    appendCompleteNal(buf, pos, naluSize, innerType)
                    pos += naluSize
                }
            }
            nalType == 28 -> {
                // RFC 6184 FU-A（分片单元）
                if (payloadLen < 2) return
                val fuHeader = buf[offset + 1].toInt() and 0xFF
                val startBit = (fuHeader and 0x80) != 0
                val endBit = (fuHeader and 0x40) != 0
                val origType = fuHeader and 0x1F

                if (startBit) {
                    fuBuffer.reset()
                    fuBuffer.write(START_CODE)
                    val reconstructedHeader = (indicator and 0xE0) or origType
                    fuBuffer.write(reconstructedHeader)
                    fuBuffer.write(buf, offset + 2, payloadLen - 2)
                    fuInProgress = true
                    fuLastSeq = seq
                    fuNalType = origType
                } else {
                    if (!fuInProgress || !isNextSeq(fuLastSeq, seq)) {
                        abortFragment()
                        return
                    }
                    fuBuffer.write(buf, offset + 2, payloadLen - 2)
                    fuLastSeq = seq
                }

                if (endBit && fuInProgress) {
                    val bytes = fuBuffer.toByteArray()
                    auBuffer.write(bytes)
                    recordNalMetadata(fuNalType, bytes)
                    fuBuffer.reset()
                    fuInProgress = false
                }
            }
        }
    }

    private fun appendCompleteNal(buf: ByteArray, offset: Int, len: Int, nalType: Int) {
        val nalWithStartCode = ByteArray(4 + len)
        START_CODE.copyInto(nalWithStartCode, 0)
        buf.copyInto(nalWithStartCode, 4, offset, offset + len)
        auBuffer.write(nalWithStartCode)
        recordNalMetadata(nalType, nalWithStartCode)
    }

    private fun recordNalMetadata(nalType: Int, annexBNal: ByteArray) {
        when (codec) {
            RtspSdpParser.VideoCodecType.H265 -> {
                when (nalType) {
                    32 -> {
                        latestVps = annexBNal
                        auHasParamSets = true
                    }
                    33 -> {
                        latestSps = annexBNal
                        auHasParamSets = true
                    }
                    34 -> {
                        latestPps = annexBNal
                        auHasParamSets = true
                    }
                    in 16..21 -> auIsKeyFrame = true
                }
            }
            RtspSdpParser.VideoCodecType.H264 -> {
                when (nalType) {
                    7 -> {
                        latestSps = annexBNal
                        auHasParamSets = true
                    }
                    8 -> {
                        latestPps = annexBNal
                        auHasParamSets = true
                    }
                    5 -> auIsKeyFrame = true
                }
            }
        }
    }

    private fun abortFragment() {
        fuBuffer.reset()
        fuInProgress = false
        fuLastSeq = -1
        auCorrupted = true
    }

    private fun flushCurrentAccessUnit(onAccessUnit: (AccessUnit) -> Unit) {
        val rawTs = auTimestamp
        val arrivalNs = auArrivalNs
        val keyFrame = auIsKeyFrame
        val hasParamSets = auHasParamSets
        val corrupted = auCorrupted
        val payload = if (!corrupted && auBuffer.size() > 0) auBuffer.toByteArray() else null

        auBuffer.reset()
        auTimestamp = -1L
        auArrivalNs = 0L
        auIsKeyFrame = false
        auHasParamSets = false
        auCorrupted = false

        if (corrupted) {
            droppedIncompleteFrames++
            return
        }
        if (payload == null || rawTs < 0L) return

        val ptsUs = toPresentationTimeUs(rawTs)
        onAccessUnit(
            AccessUnit(
                data = payload,
                presentationTimeUs = ptsUs,
                isKeyFrame = keyFrame,
                hasParameterSets = hasParamSets,
                arrivalNanoTime = arrivalNs,
            )
        )
    }

    private fun toPresentationTimeUs(rawRtpTs: Long): Long {
        if (baseRtpTimestamp < 0L) {
            baseRtpTimestamp = rawRtpTs
            lastRawRtpTimestamp = rawRtpTs
            unwrappedRtpTimestamp = 0L
            return 0L
        }
        val delta = (rawRtpTs - lastRawRtpTimestamp).toInt().toLong()
        lastRawRtpTimestamp = rawRtpTs
        unwrappedRtpTimestamp = (unwrappedRtpTimestamp + delta).coerceAtLeast(0L)
        return (unwrappedRtpTimestamp * 1_000_000L) / clockRate.coerceAtLeast(1)
    }

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        fun isNextSeq(prevSeq: Int, nextSeq: Int): Boolean =
            ((prevSeq + 1) and 0xFFFF) == (nextSeq and 0xFFFF)
    }
}
