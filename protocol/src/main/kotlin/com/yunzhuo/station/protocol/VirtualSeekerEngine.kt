package com.yunzhuo.station.protocol

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/**
 * 内置虚拟导引头协议仿真引擎：
 * 接收标准 45 字节二进制控制帧，模拟物理云台/电锁/识别/跟踪/镜头切换状态机，
 * 并按 50 Hz 产出标准 104 字节二进制遥测帧，便于在无真实硬件时于云卓 G16 上做端到端测试。
 */
class VirtualSeekerEngine(
    initialModel: SeekerModel = SeekerModel.D75,
    initialLens: AishengProtocol.LensMode = AishengProtocol.LensMode.WIDE,
) {
    data class SimulatedTarget(
        val id: String,
        val screenXNorm: Float, // 0..1
        val screenYNorm: Float, // 0..1
        val widthNorm: Float,
        val heightNorm: Float,
        val confidence: Float,
        val visible: Boolean,
    )

    data class SceneSnapshot(
        val model: SeekerModel,
        val pitchDeg: Float,
        val yawDeg: Float,
        val lensMode: AishengProtocol.LensMode,
        val detectionEnabled: Boolean,
        val trackingValid: Boolean,
        val lockedTargetIndex: Int,
        val cursorXNorm: Float,
        val cursorYNorm: Float,
        val targets: List<SimulatedTarget>,
    )

    @Volatile
    var model: SeekerModel = initialModel
        private set

    private var simTimeSec: Double = 0.0
    private var uptimeMs: Long = 0L

    private var electricLocked: Boolean = false
    private var unlockStabilizeRemainMs: Long = 0L
    private var detectionOn: Boolean = false
    private var autoLockOn: Boolean = false
    private var trackingTargetIdx: Int = -1
    private var lensMode: AishengProtocol.LensMode =
        if (initialModel.hasDualLens && initialLens != AishengProtocol.LensMode.UNKNOWN) {
            initialLens
        } else {
            AishengProtocol.LensMode.WIDE
        }

    private var pitchDeg: Float = 0f
    private var yawDeg: Float = 0f
    private var targetPitchDeg: Float = 0f
    private var targetYawDeg: Float = 0f
    private var movingToAngle: Boolean = false
    private var pitchRateDps: Float = 0f
    private var yawRateDps: Float = 0f

    // 捷联 A2416A 光标状态（像素 0..1919 / 0..1079）
    private var cursorPxX: Float = 960f
    private var cursorPxY: Float = 540f
    private var cursorVelX: Float = 0f
    private var cursorVelY: Float = 0f
    private var lastMoveAtMs: Long = 0L

    @Synchronized
    fun resetForModel(
        newModel: SeekerModel,
        initialLens: AishengProtocol.LensMode = AishengProtocol.LensMode.WIDE,
    ) {
        model = newModel
        electricLocked = false
        unlockStabilizeRemainMs = 0L
        detectionOn = false
        autoLockOn = false
        trackingTargetIdx = -1
        lensMode = if (newModel.hasDualLens && initialLens != AishengProtocol.LensMode.UNKNOWN) {
            initialLens
        } else {
            AishengProtocol.LensMode.WIDE
        }
        pitchDeg = 0f
        yawDeg = 0f
        targetPitchDeg = 0f
        targetYawDeg = 0f
        movingToAngle = false
        pitchRateDps = 0f
        yawRateDps = 0f
        cursorPxX = 960f
        cursorPxY = 540f
        cursorVelX = 0f
        cursorVelY = 0f
    }

    /**
     * 消费标准 45 字节二进制控制帧。
     */
    @Synchronized
    fun onControlBytes(raw: ByteArray): Boolean {
        val frame = runCatching { AishengProtocol.decodeControlFrame(raw) }.getOrNull() ?: return false
        when (frame.command) {
            AishengProtocol.CMD_HEARTBEAT -> return true

            AishengProtocol.CMD_FRAME_LOCK -> {
                if (!model.hasGimbal) return false
                electricLocked = true
                unlockStabilizeRemainMs = 0L
                autoLockOn = false
                trackingTargetIdx = -1
                movingToAngle = false
                pitchRateDps = 0f
                yawRateDps = 0f
            }

            AishengProtocol.CMD_FRAME_UNLOCK -> {
                if (!model.hasGimbal) return false
                electricLocked = false
                unlockStabilizeRemainMs = 200L
            }

            AishengProtocol.CMD_AUTO_RECOGNITION_ON -> {
                detectionOn = true
            }

            AishengProtocol.CMD_AUTO_RECOGNITION_OFF -> {
                detectionOn = false
                autoLockOn = false
                trackingTargetIdx = -1
            }

            AishengProtocol.CMD_AUTO_LOCK_ON -> {
                if (model.hasGimbal && electricLocked) return false
                if (!detectionOn) return false // 与真实协议一致：须先开 0x3F
                autoLockOn = true
                selectNearestTargetToCenter()
            }

            AishengProtocol.CMD_AUTO_LOCK_OFF -> {
                autoLockOn = false
                trackingTargetIdx = -1
            }

            AishengProtocol.CMD_CANCEL_LOCK -> {
                autoLockOn = false
                trackingTargetIdx = -1
            }

            AishengProtocol.CMD_DETECTOR_SWITCH -> {
                if (!model.hasDualLens) return false
                lensMode = if (lensMode == AishengProtocol.LensMode.WIDE) {
                    AishengProtocol.LensMode.TELE
                } else {
                    AishengProtocol.LensMode.WIDE
                }
                trackingTargetIdx = -1
            }

            AishengProtocol.CMD_SPECIFIED_ANGLE -> {
                if (!model.hasGimbal || electricLocked) return false
                targetYawDeg = model.clampYaw(frame.p1 / 100f)
                targetPitchDeg = model.clampPitch(frame.p2 / 100f)
                movingToAngle = true
                trackingTargetIdx = -1
                autoLockOn = false
            }

            AishengProtocol.CMD_RECENTER -> {
                if (!model.hasGimbal || electricLocked) return false
                targetYawDeg = 0f
                targetPitchDeg = 0f
                movingToAngle = true
                trackingTargetIdx = -1
                autoLockOn = false
            }

            AishengProtocol.CMD_FRAME_MOVE -> {
                if (model.hasGimbal) {
                    if (electricLocked) return false
                    // 若外部采用速度帧控制，按 0.1°/s 步进
                    yawRateDps = (frame.p1.coerceIn(-100, 100)) * 0.1f
                    pitchRateDps = (frame.p2.coerceIn(-100, 100)) * 0.1f
                    movingToAngle = false
                    if (frame.p1 != 0 || frame.p2 != 0) {
                        trackingTargetIdx = -1
                    }
                    lastMoveAtMs = uptimeMs
                } else {
                    // 捷联 A2416A：0xB1 移动十字光标
                    cursorVelX = frame.p1.coerceIn(-100, 100) * 6f // px/s
                    cursorVelY = -frame.p2.coerceIn(-100, 100) * 6f
                    lastMoveAtMs = uptimeMs
                }
            }

            AishengProtocol.CMD_CURSOR_LOCK -> {
                if (model.hasGimbal && electricLocked) return false
                selectNearestTargetToCursor()
            }

            else -> return false
        }
        return true
    }

    /**
     * 步进仿真物理状态，并编码产出标准 104 字节二进制遥测帧。
     */
    @Synchronized
    fun stepAndEncodeTelemetry(dtMs: Long = 20L): ByteArray {
        val dtSec = (dtMs / 1000.0).coerceIn(0.001, 0.2)
        simTimeSec += dtSec
        uptimeMs += dtMs

        if (unlockStabilizeRemainMs > 0L) {
            unlockStabilizeRemainMs = (unlockStabilizeRemainMs - dtMs).coerceAtLeast(0L)
        }

        // 模拟两架空中靶机的世界方位/俯仰轨迹
        val worldTargets = computeWorldTargets()

        if (model.hasGimbal) {
            if (!electricLocked && unlockStabilizeRemainMs == 0L) {
                if (autoLockOn && trackingTargetIdx < 0) {
                    selectNearestTargetToCenter()
                }
                if (trackingTargetIdx in worldTargets.indices) {
                    val (tYaw, tPitch, _) = worldTargets[trackingTargetIdx]
                    val dyaw = model.clampYaw(tYaw) - yawDeg
                    val dpitch = model.clampPitch(tPitch) - pitchDeg
                    yawRateDps = (dyaw * 4f).coerceIn(-45f, 45f)
                    pitchRateDps = (dpitch * 4f).coerceIn(-45f, 45f)
                    yawDeg = model.clampYaw(yawDeg + yawRateDps * dtSec.toFloat())
                    pitchDeg = model.clampPitch(pitchDeg + pitchRateDps * dtSec.toFloat())
                } else if (movingToAngle) {
                    val maxRate = 60f
                    val dyaw = targetYawDeg - yawDeg
                    val dpitch = targetPitchDeg - pitchDeg
                    val stepYaw = sign(dyaw) * minOf(abs(dyaw), maxRate * dtSec.toFloat())
                    val stepPitch = sign(dpitch) * minOf(abs(dpitch), maxRate * dtSec.toFloat())
                    yawDeg = model.clampYaw(yawDeg + stepYaw)
                    pitchDeg = model.clampPitch(pitchDeg + stepPitch)
                    yawRateDps = if (dtSec > 0) (stepYaw / dtSec.toFloat()) else 0f
                    pitchRateDps = if (dtSec > 0) (stepPitch / dtSec.toFloat()) else 0f
                    if (abs(targetYawDeg - yawDeg) < 0.05f && abs(targetPitchDeg - pitchDeg) < 0.05f) {
                        yawDeg = targetYawDeg
                        pitchDeg = targetPitchDeg
                        yawRateDps = 0f
                        pitchRateDps = 0f
                        movingToAngle = false
                    }
                } else {
                    if (uptimeMs - lastMoveAtMs > 500L) {
                        yawRateDps = 0f
                        pitchRateDps = 0f
                    }
                    yawDeg = model.clampYaw(yawDeg + yawRateDps * dtSec.toFloat())
                    pitchDeg = model.clampPitch(pitchDeg + pitchRateDps * dtSec.toFloat())
                }
            }
        } else {
            // 捷联 A2416A 光标移动
            if (uptimeMs - lastMoveAtMs > 500L) {
                cursorVelX = 0f
                cursorVelY = 0f
            }
            cursorPxX = (cursorPxX + cursorVelX * dtSec.toFloat()).coerceIn(60f, 1860f)
            cursorPxY = (cursorPxY + cursorVelY * dtSec.toFloat()).coerceIn(60f, 1020f)
            if (autoLockOn && trackingTargetIdx < 0) {
                selectNearestTargetToCenter()
            }
        }

        val projected = projectTargets(worldTargets)
        val trackingValid = trackingTargetIdx in projected.indices && projected[trackingTargetIdx].visible
        if (!trackingValid) {
            trackingTargetIdx = -1
        }

        val selfCheck = if (unlockStabilizeRemainMs > 0L) 3 else 1
        var workStatus = (lensMode.bits and 0x03) shl 3
        workStatus = workStatus or (0x02 shl 5) // 车辆/无人机算法
        workStatus = workStatus or 0x80 // RTP/视频有效
        if (trackingValid) workStatus = workStatus or 0x01

        val servo = when {
            !model.hasGimbal -> AishengProtocol.ServoState.STABILIZED
            electricLocked -> AishengProtocol.ServoState.ELECTRIC_LOCK
            trackingValid -> AishengProtocol.ServoState.TRACKING
            movingToAngle || abs(yawRateDps) > 0.1f || abs(pitchRateDps) > 0.1f -> AishengProtocol.ServoState.FOLLOW
            else -> AishengProtocol.ServoState.STABILIZED
        }
        val statusControl1 = (servo.code and 0x07) shl 5

        val seekerMode = when {
            autoLockOn -> AishengProtocol.SeekerMode.AUTO_LOCK
            detectionOn -> AishengProtocol.SeekerMode.AUTO_RECOGNITION
            else -> AishengProtocol.SeekerMode.MANUAL
        }
        val statusControl2 = 0x01 or ((seekerMode.bits and 0x03) shl 2)

        val targetSlots = if (detectionOn) {
            projected.filter { it.visible }.take(4).map {
                AishengProtocol.TargetSlot(type = 4, confidence = it.confidence)
            }
        } else {
            emptyList()
        }

        val locked = if (trackingValid) projected[trackingTargetIdx] else null
        val gateX = if (locked != null) (locked.screenXNorm * 1920f).roundToInt() else cursorPxX.roundToInt()
        val gateY = if (locked != null) (locked.screenYNorm * 1080f).roundToInt() else cursorPxY.roundToInt()
        val gateW = if (locked != null) (locked.widthNorm * 1920f).roundToInt() else 0
        val gateH = if (locked != null) (locked.heightNorm * 1080f).roundToInt() else 0

        val frame = AishengProtocol.TelemetryFrame(
            selfCheck = selfCheck,
            workStatus = workStatus,
            pitchDeg = pitchDeg,
            yawDeg = yawDeg,
            gateX = gateX,
            gateY = gateY,
            gyroPitchRateDps = pitchRateDps.coerceIn(-20f, 20f),
            gyroYawRateDps = yawRateDps.coerceIn(-20f, 20f),
            pitchOffsetDeg = if (locked != null) ((0.5f - locked.screenYNorm) * 18f) else 0f,
            yawOffsetDeg = if (locked != null) ((locked.screenXNorm - 0.5f) * 32f) else 0f,
            trackConfidence = if (trackingValid) 25.5f else 0f,
            losPitchRateDps = pitchRateDps.coerceIn(-20f, 20f),
            losYawRateDps = yawRateDps.coerceIn(-20f, 20f),
            statusControl1 = statusControl1,
            autonomousState = if (detectionOn) 1 else 0,
            targets = targetSlots,
            statusControl2 = statusControl2,
            gateWidth = gateW,
            gateHeight = gateH,
            trackTargetType = if (trackingValid) 4 else 0,
            ipSegment = 8,
            ipHost = 2,
            deviceTimestampMs = uptimeMs,
        )
        return AishengProtocol.encodeTelemetryFrame(frame)
    }

    @Synchronized
    fun snapshotScene(): SceneSnapshot {
        val projected = projectTargets(computeWorldTargets())
        val valid = trackingTargetIdx in projected.indices && projected[trackingTargetIdx].visible
        return SceneSnapshot(
            model = model,
            pitchDeg = pitchDeg,
            yawDeg = yawDeg,
            lensMode = lensMode,
            detectionEnabled = detectionOn,
            trackingValid = valid,
            lockedTargetIndex = if (valid) trackingTargetIdx else -1,
            cursorXNorm = (cursorPxX / 1920f).coerceIn(0f, 1f),
            cursorYNorm = (cursorPxY / 1080f).coerceIn(0f, 1f),
            targets = projected,
        )
    }

    private fun computeWorldTargets(): List<Triple<Float, Float, Float>> {
        val t1Yaw = (sin(simTimeSec * 0.45) * 9.0).toFloat()
        val t1Pitch = (-8.0 + cos(simTimeSec * 0.32) * 3.5).toFloat()
        val t2Yaw = (14.0 + cos(simTimeSec * 0.30) * 5.0).toFloat()
        val t2Pitch = (-16.0 + sin(simTimeSec * 0.40) * 2.5).toFloat()
        return listOf(
            Triple(t1Yaw, t1Pitch, 0.94f),
            Triple(t2Yaw, t2Pitch, 0.83f),
        )
    }

    private fun projectTargets(worldTargets: List<Triple<Float, Float, Float>>): List<SimulatedTarget> {
        val zoom = if (model.hasDualLens && lensMode == AishengProtocol.LensMode.TELE) 2.4f else 1.0f
        val hfovHalf = 22f / zoom
        val vfovHalf = 12.4f / zoom
        return worldTargets.mapIndexed { index, (ty, tp, conf) ->
            val sx = 0.5f + ((ty - yawDeg) / (2f * hfovHalf))
            val sy = 0.5f - ((tp - pitchDeg) / (2f * vfovHalf))
            val visible = sx in 0.04f..0.96f && sy in 0.06f..0.94f
            SimulatedTarget(
                id = "UAV-${index + 1}",
                screenXNorm = sx,
                screenYNorm = sy,
                widthNorm = 0.045f * zoom,
                heightNorm = 0.055f * zoom,
                confidence = conf,
                visible = visible,
            )
        }
    }

    private fun selectNearestTargetToCenter() {
        val projected = projectTargets(computeWorldTargets())
        val best = projected.withIndex()
            .filter { it.value.visible }
            .minByOrNull { hypot((it.value.screenXNorm - 0.5f).toDouble(), (it.value.screenYNorm - 0.5f).toDouble()) }
        trackingTargetIdx = best?.index ?: -1
    }

    private fun selectNearestTargetToCursor() {
        val cx = cursorPxX / 1920f
        val cy = cursorPxY / 1080f
        val projected = projectTargets(computeWorldTargets())
        val best = projected.withIndex()
            .filter { it.value.visible }
            .minByOrNull { hypot((it.value.screenXNorm - cx).toDouble(), (it.value.screenYNorm - cy).toDouble()) }
        trackingTargetIdx = best?.index ?: -1
    }
}
