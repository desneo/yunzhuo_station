package com.yunzhuo.station.protocol

import kotlin.math.roundToInt

/**
 * 艾晟标准导引头通信协议 V3.0 二进制编解码器（适用于 D75 / D65 / 捷联 A2416A）。
 *
 * - 控制帧：45 字节，帧头 0xAA 0x55，长度 0x2D，小端，校验和为字节 3..43 求和取低 8 位。
 * - 遥测帧：104 字节，帧头 0x55 0xAA，长度 0x68，小端，校验和为字节 3..102 求和取低 8 位。
 */
object AishengProtocol {
    const val CONTROL_SIZE = 45
    const val CONTROL_HEADER_0: Byte = 0xAA.toByte()
    const val CONTROL_HEADER_1: Byte = 0x55.toByte()
    const val CONTROL_LENGTH_BYTE: Byte = 0x2D.toByte()

    const val TELEMETRY_SIZE = 104
    const val TELEMETRY_HEADER_0: Byte = 0x55.toByte()
    const val TELEMETRY_HEADER_1: Byte = 0xAA.toByte()
    const val TELEMETRY_LENGTH_BYTE: Byte = 0x68.toByte()

    // 开关控制量 / 命令码
    const val CMD_HEARTBEAT = 0x00
    const val CMD_FRAME_MOVE = 0xB1
    const val CMD_POINT_LOCK = 0xB7
    const val CMD_CURSOR_LOCK = 0xE8
    const val CMD_CANCEL_LOCK = 0x8E
    const val CMD_FRAME_LOCK = 0xE9
    const val CMD_FRAME_UNLOCK = 0x9E
    const val CMD_SPECIFIED_ANGLE = 0x90
    const val CMD_RECENTER = 0x91
    const val CMD_DETECTOR_SWITCH = 0x53
    const val CMD_AUTO_RECOGNITION_ON = 0x3F
    const val CMD_AUTO_RECOGNITION_OFF = 0xF3
    const val CMD_AUTO_LOCK_ON = 0x5F
    const val CMD_AUTO_LOCK_OFF = 0xF5

    enum class LensMode(val bits: Int, val label: String) {
        UNKNOWN(0, "未知"),
        WIDE(1, "短焦"),
        TELE(2, "长焦");

        companion object {
            fun fromBits(bits: Int): LensMode = when (bits and 0x03) {
                1 -> WIDE
                2 -> TELE
                else -> UNKNOWN
            }
        }
    }

    enum class ServoState(val code: Int, val label: String, val isLocked: Boolean) {
        RECENTER_LOCK(0, "归中电锁", true),
        ELECTRIC_LOCK(1, "已电锁", true),
        STOW_LOCK(2, "收藏电锁", true),
        GEO_TRACK(3, "地理跟踪", false),
        STABILIZED(4, "自稳", false),
        FOLLOW(5, "随动", false),
        TRACKING(6, "跟踪", false),
        UNKNOWN(7, "未知", false);

        companion object {
            fun fromCode(code: Int): ServoState =
                entries.firstOrNull { it.code == (code and 0x07) } ?: UNKNOWN
        }
    }

    enum class SeekerMode(val bits: Int, val label: String) {
        MANUAL(0, "手动"),
        BACKGROUND_LOCK(1, "背景锁定"),
        AUTO_RECOGNITION(2, "自主识别"),
        AUTO_LOCK(3, "自动锁定");

        companion object {
            fun fromBits(bits: Int): SeekerMode =
                entries.firstOrNull { it.bits == (bits and 0x03) } ?: MANUAL
        }
    }

    data class ControlFrame(
        val command: Int,
        val p1: Int = 0,
        val p2: Int = 0,
        val p3: Int = 0,
        val p4: Int = 0,
        val timestampMs: Long = 0L,
    )

    data class TargetSlot(
        val type: Int,
        val confidence: Float,
    )

    data class TelemetryFrame(
        val selfCheck: Int,
        val workStatus: Int,
        val pitchDeg: Float,
        val yawDeg: Float,
        val gateX: Int,
        val gateY: Int,
        val gyroPitchRateDps: Float,
        val gyroYawRateDps: Float,
        val pitchOffsetDeg: Float,
        val yawOffsetDeg: Float,
        val trackConfidence: Float,
        val losPitchRateDps: Float,
        val losYawRateDps: Float,
        val statusControl1: Int,
        val autonomousState: Int,
        val targets: List<TargetSlot>,
        val statusControl2: Int,
        val gateWidth: Int,
        val gateHeight: Int,
        val trackTargetType: Int,
        val ipSegment: Int,
        val ipHost: Int,
        val deviceTimestampMs: Long,
    ) {
        val trackingValid: Boolean get() = (workStatus and 0x01) != 0
        val lensMode: LensMode get() = LensMode.fromBits((workStatus ushr 3) and 0x03)
        val servoState: ServoState get() = ServoState.fromCode((statusControl1 ushr 5) and 0x07)
        val isElectricLocked: Boolean get() = servoState.isLocked
        val seekerMode: SeekerMode get() = SeekerMode.fromBits((statusControl2 ushr 2) and 0x03)
        val zoomFactor: Int
            get() = when (statusControl2 and 0x03) {
                2 -> 2
                3 -> 4
                else -> 1
            }
        val detectionEnabled: Boolean
            get() = autonomousState == 1 ||
                seekerMode == SeekerMode.AUTO_RECOGNITION ||
                seekerMode == SeekerMode.AUTO_LOCK
        val autoLockEnabled: Boolean get() = seekerMode == SeekerMode.AUTO_LOCK
        val detectedTargetCount: Int get() = targets.count { it.type != 0 }
        val deviceIp: String get() = "192.168.$ipSegment.$ipHost"
    }

    fun checksum(data: ByteArray, start: Int, endExclusive: Int): Byte {
        var sum = 0
        for (i in start until endExclusive) {
            sum += data[i].toInt() and 0xFF
        }
        return (sum and 0xFF).toByte()
    }

    fun encodeControlFrame(frame: ControlFrame): ByteArray {
        val buf = ByteArray(CONTROL_SIZE)
        buf[0] = CONTROL_HEADER_0
        buf[1] = CONTROL_HEADER_1
        buf[2] = CONTROL_LENGTH_BYTE
        buf[3] = (frame.command and 0xFF).toByte()
        putS16LE(buf, 4, frame.p1.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
        putS16LE(buf, 6, frame.p2.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
        putU16LE(buf, 8, frame.p3.coerceIn(0, 0xFFFF))
        putU16LE(buf, 10, frame.p4.coerceIn(0, 0xFFFF))
        putU32LE(buf, 40, frame.timestampMs)
        buf[44] = checksum(buf, 3, 44)
        return buf
    }

    fun decodeControlFrame(data: ByteArray): ControlFrame {
        require(data.size == CONTROL_SIZE) { "控制帧长度必须为 45 字节，实际 ${data.size}" }
        require(data[0] == CONTROL_HEADER_0 && data[1] == CONTROL_HEADER_1) { "控制帧头错误" }
        require(data[2] == CONTROL_LENGTH_BYTE) { "控制帧长度字节错误" }
        val expected = checksum(data, 3, 44)
        require(data[44] == expected) { "控制帧校验和错误" }
        return ControlFrame(
            command = data[3].toInt() and 0xFF,
            p1 = getS16LE(data, 4),
            p2 = getS16LE(data, 6),
            p3 = getU16LE(data, 8),
            p4 = getU16LE(data, 10),
            timestampMs = getU32LE(data, 40),
        )
    }

    fun encodeAngleCommand(yawDeg: Float, pitchDeg: Float, timestampMs: Long = 0L): ByteArray =
        encodeControlFrame(
            ControlFrame(
                command = CMD_SPECIFIED_ANGLE,
                p1 = (yawDeg * 100f).roundToInt(),
                p2 = (pitchDeg * 100f).roundToInt(),
                timestampMs = timestampMs,
            )
        )

    fun encodeTelemetryFrame(frame: TelemetryFrame): ByteArray {
        val buf = ByteArray(TELEMETRY_SIZE)
        buf[0] = TELEMETRY_HEADER_0
        buf[1] = TELEMETRY_HEADER_1
        buf[2] = TELEMETRY_LENGTH_BYTE
        buf[3] = (frame.selfCheck and 0xFF).toByte()
        buf[4] = (frame.workStatus and 0xFF).toByte()
        putS16LE(buf, 5, (frame.pitchDeg * 100f).roundToInt())
        putS16LE(buf, 7, (frame.yawDeg * 100f).roundToInt())
        putS16LE(buf, 9, frame.gateX)
        putS16LE(buf, 11, frame.gateY)
        putS16LE(buf, 13, (frame.gyroPitchRateDps.coerceIn(-20f, 20f) * 100f).roundToInt())
        putS16LE(buf, 15, (frame.gyroYawRateDps.coerceIn(-20f, 20f) * 100f).roundToInt())
        putS16LE(buf, 17, (frame.pitchOffsetDeg.coerceIn(-20f, 20f) * 100f).roundToInt())
        putS16LE(buf, 19, (frame.yawOffsetDeg.coerceIn(-20f, 20f) * 100f).roundToInt())
        buf[21] = (frame.trackConfidence * 10f).roundToInt().coerceIn(0, 255).toByte()
        putS16LE(buf, 22, (frame.losPitchRateDps.coerceIn(-20f, 20f) * 100f).roundToInt())
        putS16LE(buf, 24, (frame.losYawRateDps.coerceIn(-20f, 20f) * 100f).roundToInt())
        buf[26] = (frame.statusControl1 and 0xFF).toByte()
        buf[27] = (frame.autonomousState and 0xFF).toByte()
        for (i in 0 until 4) {
            val slot = frame.targets.getOrNull(i)
            val base = 28 + i * 12
            if (slot != null && slot.type != 0) {
                buf[base] = (slot.type and 0xFF).toByte()
                buf[base + 1] = (slot.confidence * 100f).roundToInt().coerceIn(0, 100).toByte()
            }
        }
        buf[76] = (frame.statusControl2 and 0xFF).toByte()
        putU16LE(buf, 77, frame.gateWidth)
        putU16LE(buf, 79, frame.gateHeight)
        buf[87] = (frame.trackTargetType and 0xFF).toByte()
        buf[97] = (frame.ipSegment and 0xFF).toByte()
        buf[98] = (frame.ipHost and 0xFF).toByte()
        putU32LE(buf, 99, frame.deviceTimestampMs)
        buf[103] = checksum(buf, 3, 103)
        return buf
    }

    fun decodeTelemetryFrame(data: ByteArray): TelemetryFrame {
        require(data.size == TELEMETRY_SIZE) { "遥测帧长度必须为 104 字节，实际 ${data.size}" }
        require(data[0] == TELEMETRY_HEADER_0 && data[1] == TELEMETRY_HEADER_1) { "遥测帧头错误" }
        require(data[2] == TELEMETRY_LENGTH_BYTE) { "遥测帧长度字节错误" }
        val expected = checksum(data, 3, 103)
        require(data[103] == expected) { "遥测帧校验和错误" }

        val targets = List(4) { i ->
            val base = 28 + i * 12
            TargetSlot(
                type = data[base].toInt() and 0xFF,
                confidence = (data[base + 1].toInt() and 0xFF) / 100f,
            )
        }

        return TelemetryFrame(
            selfCheck = data[3].toInt() and 0xFF,
            workStatus = data[4].toInt() and 0xFF,
            pitchDeg = getS16LE(data, 5) / 100f,
            yawDeg = getS16LE(data, 7) / 100f,
            gateX = getS16LE(data, 9),
            gateY = getS16LE(data, 11),
            gyroPitchRateDps = getS16LE(data, 13) / 100f,
            gyroYawRateDps = getS16LE(data, 15) / 100f,
            pitchOffsetDeg = getS16LE(data, 17) / 100f,
            yawOffsetDeg = getS16LE(data, 19) / 100f,
            trackConfidence = (data[21].toInt() and 0xFF) / 10f,
            losPitchRateDps = getS16LE(data, 22) / 100f,
            losYawRateDps = getS16LE(data, 24) / 100f,
            statusControl1 = data[26].toInt() and 0xFF,
            autonomousState = data[27].toInt() and 0xFF,
            targets = targets,
            statusControl2 = data[76].toInt() and 0xFF,
            gateWidth = getU16LE(data, 77),
            gateHeight = getU16LE(data, 79),
            trackTargetType = data[87].toInt() and 0xFF,
            ipSegment = data[97].toInt() and 0xFF,
            ipHost = data[98].toInt() and 0xFF,
            deviceTimestampMs = getU32LE(data, 99),
        )
    }

    /**
     * TCP 字节流同步解析器：处理粘包、拆包及坏字节重同步。
     */
    class TelemetryStreamParser {
        private val buffer = ArrayList<Byte>(TELEMETRY_SIZE * 4)

        fun feed(bytes: ByteArray, length: Int = bytes.size): List<TelemetryFrame> {
            for (i in 0 until length) {
                buffer.add(bytes[i])
            }
            val frames = mutableListOf<TelemetryFrame>()
            while (buffer.size >= TELEMETRY_SIZE) {
                if (buffer[0] != TELEMETRY_HEADER_0 ||
                    buffer[1] != TELEMETRY_HEADER_1 ||
                    buffer[2] != TELEMETRY_LENGTH_BYTE
                ) {
                    buffer.removeAt(0)
                    continue
                }
                val candidate = ByteArray(TELEMETRY_SIZE) { buffer[it] }
                val expected = checksum(candidate, 3, 103)
                if (candidate[103] != expected) {
                    buffer.removeAt(0)
                    continue
                }
                frames.add(decodeTelemetryFrame(candidate))
                repeat(TELEMETRY_SIZE) { buffer.removeAt(0) }
            }
            return frames
        }

        fun reset() {
            buffer.clear()
        }
    }

    private fun putS16LE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU16LE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32LE(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun getS16LE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun getU16LE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt() and 0xFF
        return (hi shl 8) or lo
    }

    private fun getU32LE(buf: ByteArray, offset: Int): Long {
        val b0 = (buf[offset].toInt() and 0xFF).toLong()
        val b1 = (buf[offset + 1].toInt() and 0xFF).toLong()
        val b2 = (buf[offset + 2].toInt() and 0xFF).toLong()
        val b3 = (buf[offset + 3].toInt() and 0xFF).toLong()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }
}
