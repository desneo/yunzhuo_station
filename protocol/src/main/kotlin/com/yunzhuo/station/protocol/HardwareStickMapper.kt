package com.yunzhuo.station.protocol

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 云卓 G16 硬件小摇杆（X3/Y3）通道映射与增量角速度积分器（纯 JVM，无 Android 依赖）。
 *
 * 物理小摇杆带弹簧自动回中（标准范围 1000～2000，中位 1500），而屏幕右下角虚拟摇杆为无回弹松手保持。
 * 因此本映射器采用「死区重映射 + 增量角速度积分」：
 * - 推动超过死区时，按偏移比例连续叠加目标偏航/俯仰角并按当前机型机械限位钳制；
 * - 松手回到死区后，增量归零，目标角保持在最终位置不回弹，并触发一次 justReleased 边沿事件用于落盘。
 */
object HardwareStickMapper {

    const val MIN_VALID_RAW = 800
    const val MAX_VALID_RAW = 2200
    const val DEFAULT_CENTER = 1500
    const val DEFAULT_HALF_RANGE = 500
    const val DEFAULT_DEADZONE = 60
    const val DEFAULT_MAX_SPEED_DPS = 45f
    const val MAX_STEP_DT_SEC = 0.25f

    data class StickConfig(
        val enabled: Boolean = true,
        val yawChannel: Int = 13,
        val pitchChannel: Int = 14,
        val invertYaw: Boolean = false,
        val invertPitch: Boolean = false,
        val centerValue: Int = DEFAULT_CENTER,
        val halfRange: Int = DEFAULT_HALF_RANGE,
        val deadzone: Int = DEFAULT_DEADZONE,
        val maxSpeedDps: Float = DEFAULT_MAX_SPEED_DPS,
    ) {
        fun sanitized(): StickConfig = copy(
            yawChannel = yawChannel.coerceIn(1, 16),
            pitchChannel = pitchChannel.coerceIn(1, 16),
            centerValue = centerValue.coerceIn(1200, 1800),
            halfRange = halfRange.coerceIn(100, 1000),
            deadzone = deadzone.coerceIn(0, 300),
            maxSpeedDps = maxSpeedDps.coerceIn(5f, 180f),
        )
    }

    data class GimbalStepResult(
        val yawDeg: Float,
        val pitchDeg: Float,
        val normX: Float,
        val normY: Float,
        val active: Boolean,
        val justReleased: Boolean,
    )

    data class JielianStepResult(
        val dx: Int,
        val dy: Int,
        val normX: Float,
        val normY: Float,
        val active: Boolean,
        val justReleased: Boolean,
    )

    data class ActiveChannelSample(
        val channel1Based: Int,
        val rawValue: Int,
        val deltaFromBaseline: Int,
    )

    /**
     * 将单轴原始杆量（1000～2000）做死区裁剪与平滑归一化到 [-1f, 1f]。
     * 越界无效值（如未映射通道上报 0）视为中位 0f，防止云台误触发满速漂移。
     */
    fun normalizeAxis(
        raw: Int,
        center: Int = DEFAULT_CENTER,
        halfRange: Int = DEFAULT_HALF_RANGE,
        deadzone: Int = DEFAULT_DEADZONE,
        invert: Boolean = false,
    ): Float {
        if (raw !in MIN_VALID_RAW..MAX_VALID_RAW) return 0f
        val delta = raw - center
        val absDelta = abs(delta)
        val safeDeadzone = deadzone.coerceIn(0, (halfRange - 1).coerceAtLeast(0))
        if (absDelta <= safeDeadzone) return 0f
        val effectiveSpan = (halfRange - safeDeadzone).coerceAtLeast(1)
        val magnitude = ((absDelta - safeDeadzone).toFloat() / effectiveSpan.toFloat()).coerceIn(0f, 1f)
        val signed = if (delta >= 0) magnitude else -magnitude
        return if (invert) -signed else signed
    }

    /**
     * 从 16 路原始通道数组中读取并归一化配置的偏航/俯仰两轴（1-based 通道号）。
     */
    fun readNormalizedAxes(rawChannels: IntArray, config: StickConfig): Pair<Float, Float> {
        val cfg = config.sanitized()
        val rawYaw = rawChannels.getOrNull(cfg.yawChannel - 1) ?: return 0f to 0f
        val rawPitch = rawChannels.getOrNull(cfg.pitchChannel - 1) ?: return 0f to 0f
        val nx = normalizeAxis(rawYaw, cfg.centerValue, cfg.halfRange, cfg.deadzone, cfg.invertYaw)
        val ny = normalizeAxis(rawPitch, cfg.centerValue, cfg.halfRange, cfg.deadzone, cfg.invertPitch)
        return nx to ny
    }

    /**
     * 云台导引头（D65 / D75）增量角速度积分单步更新。
     */
    fun stepGimbal(
        currentYawDeg: Float,
        currentPitchDeg: Float,
        rawChannels: IntArray,
        dtSec: Float,
        model: SeekerModel,
        config: StickConfig,
        wasActive: Boolean,
    ): GimbalStepResult {
        if (!config.enabled || !model.hasGimbal) {
            return GimbalStepResult(
                yawDeg = model.clampYaw(currentYawDeg),
                pitchDeg = model.clampPitch(currentPitchDeg),
                normX = 0f,
                normY = 0f,
                active = false,
                justReleased = wasActive,
            )
        }
        val cfg = config.sanitized()
        val (nx, ny) = readNormalizedAxes(rawChannels, cfg)
        val active = nx != 0f || ny != 0f
        if (!active) {
            return GimbalStepResult(
                yawDeg = model.clampYaw(currentYawDeg),
                pitchDeg = model.clampPitch(currentPitchDeg),
                normX = 0f,
                normY = 0f,
                active = false,
                justReleased = wasActive,
            )
        }
        val safeDt = dtSec.coerceIn(0f, MAX_STEP_DT_SEC)
        val nextYaw = model.clampYaw(currentYawDeg + nx * cfg.maxSpeedDps * safeDt)
        val nextPitch = model.clampPitch(currentPitchDeg + ny * cfg.maxSpeedDps * safeDt)
        return GimbalStepResult(
            yawDeg = nextYaw,
            pitchDeg = nextPitch,
            normX = nx,
            normY = ny,
            active = true,
            justReleased = false,
        )
    }

    /**
     * 无云台捷联 A2416A 光标移动量（0xB1，-100..+100）单步换算。
     */
    fun stepJielianCursor(
        rawChannels: IntArray,
        config: StickConfig,
        wasActive: Boolean,
    ): JielianStepResult {
        if (!config.enabled) {
            return JielianStepResult(0, 0, 0f, 0f, active = false, justReleased = wasActive)
        }
        val cfg = config.sanitized()
        val (nx, ny) = readNormalizedAxes(rawChannels, cfg)
        val active = nx != 0f || ny != 0f
        if (!active) {
            return JielianStepResult(0, 0, 0f, 0f, active = false, justReleased = wasActive)
        }
        val dx = (nx * 100f).roundToInt().coerceIn(-100, 100)
        val dy = (ny * 100f).roundToInt().coerceIn(-100, 100)
        return JielianStepResult(dx, dy, nx, ny, active = true, justReleased = false)
    }

    /**
     * 对比打开设置页时的基准快照，提取当前明显跳动的通道列表（按变化幅度降序）。
     * 用于在设置弹窗内实时识别红框 X3/Y3 对应的通道号，不受停在 1000/2000 的拨动开关干扰。
     */
    fun detectActiveChannels(
        rawChannels: IntArray,
        baseline: IntArray?,
        threshold: Int = 45,
        limit: Int = 4,
    ): List<ActiveChannelSample> {
        val result = ArrayList<ActiveChannelSample>()
        for (i in rawChannels.indices) {
            val raw = rawChannels[i]
            if (raw !in MIN_VALID_RAW..MAX_VALID_RAW) continue
            val base = baseline?.getOrNull(i)?.takeIf { it in MIN_VALID_RAW..MAX_VALID_RAW } ?: DEFAULT_CENTER
            val delta = raw - base
            if (abs(delta) >= threshold) {
                result.add(ActiveChannelSample(channel1Based = i + 1, rawValue = raw, deltaFromBaseline = delta))
            }
        }
        result.sortByDescending { abs(it.deltaFromBaseline) }
        return if (result.size > limit) result.subList(0, limit) else result
    }
}
