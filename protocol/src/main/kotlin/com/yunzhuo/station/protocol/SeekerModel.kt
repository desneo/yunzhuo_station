package com.yunzhuo.station.protocol

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 支持的三款导引头型号及其物理能力与限位约束。
 */
enum class SeekerModel(
    val id: String,
    val displayName: String,
    val hasGimbal: Boolean,
    val hasDualLens: Boolean,
    val pitchMinDeg: Float,
    val pitchMaxDeg: Float,
    val yawMinDeg: Float,
    val yawMaxDeg: Float,
    val discreteCooldownMs: Long,
    val moveCooldownMs: Long,
) {
    D75(
        id = "d75",
        displayName = "艾晟 D75",
        hasGimbal = true,
        hasDualLens = true,
        pitchMinDeg = -80f,
        pitchMaxDeg = 30f,
        yawMinDeg = -60f,
        yawMaxDeg = 60f,
        discreteCooldownMs = 55L,
        moveCooldownMs = 65L,
    ),
    D65(
        id = "d65",
        displayName = "艾晟 D65",
        hasGimbal = true,
        hasDualLens = true,
        pitchMinDeg = -85f,
        pitchMaxDeg = 25f,
        yawMinDeg = -110f,
        yawMaxDeg = 110f,
        discreteCooldownMs = 55L,
        moveCooldownMs = 65L,
    ),
    JIELIAN(
        id = "jielian",
        displayName = "捷联 A2416A",
        hasGimbal = false,
        hasDualLens = false,
        pitchMinDeg = 0f,
        pitchMaxDeg = 0f,
        yawMinDeg = 0f,
        yawMaxDeg = 0f,
        discreteCooldownMs = 250L,
        moveCooldownMs = 65L,
    );

    fun clampPitch(deg: Float): Float =
        if (!hasGimbal) 0f else deg.coerceIn(pitchMinDeg, pitchMaxDeg)

    fun clampYaw(deg: Float): Float =
        if (!hasGimbal) 0f else deg.coerceIn(yawMinDeg, yawMaxDeg)

    /**
     * 将无回弹二维摇杆归一化坐标 (nx, ny) ∈ [-1, 1] 分段线性映射为绝对目标角 (yaw, pitch)。
     * 圆心 (0, 0) 严格对应机械零位 (0°, 0°)，外缘到达当前机型的机械限位。
     */
    fun normToAngles(nx: Float, ny: Float): Pair<Float, Float> {
        if (!hasGimbal) return 0f to 0f
        val x = nx.coerceIn(-1f, 1f)
        val y = ny.coerceIn(-1f, 1f)
        val yaw = if (x >= 0f) x * yawMaxDeg else -x * yawMinDeg
        val pitch = if (y >= 0f) y * pitchMaxDeg else -y * pitchMinDeg
        return clampYaw(yaw) to clampPitch(pitch)
    }

    /**
     * 将云台角度 (yaw, pitch) 反向映射为圆形摇杆归一化坐标 (nx, ny)，并执行单位圆裁剪。
     */
    fun anglesToNorm(yawDeg: Float, pitchDeg: Float): Pair<Float, Float> {
        if (!hasGimbal) return 0f to 0f
        var nx = when {
            yawDeg >= 0f && yawMaxDeg > 0f -> yawDeg / yawMaxDeg
            yawDeg < 0f && yawMinDeg < 0f -> -yawDeg / yawMinDeg
            else -> 0f
        }
        var ny = when {
            pitchDeg >= 0f && pitchMaxDeg > 0f -> pitchDeg / pitchMaxDeg
            pitchDeg < 0f && pitchMinDeg < 0f -> -pitchDeg / pitchMinDeg
            else -> 0f
        }
        val dist = hypot(nx.toDouble(), ny.toDouble()).toFloat()
        if (dist > 1f) {
            nx /= dist
            ny /= dist
        }
        return max(-1f, min(1f, nx)) to max(-1f, min(1f, ny))
    }

    companion object {
        fun fromId(id: String?): SeekerModel =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: D75
    }
}
