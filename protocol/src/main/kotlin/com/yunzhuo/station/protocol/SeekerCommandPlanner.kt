package com.yunzhuo.station.protocol

import kotlin.math.roundToInt

/**
 * 导引头命令联动规划器（纯函数无副作用，便于单元测试）：
 * - 开启自动锁定时若目标检测未开启，自动前置插入 0x3F 并在冷却后发送 0x5F；
 * - 关闭目标检测时若自动锁定已开启，先发送 0xF5 再发送 0xF3；
 * - 捷联 A2416A 自动拦截不支持的云台电锁、指定角度、归中与镜头切换指令。
 */
object SeekerCommandPlanner {

    data class PlannedStep(
        val frame: AishengProtocol.ControlFrame,
        val delayBeforeMs: Long,
        val description: String,
    )

    sealed class PlanResult {
        data class Commands(val steps: List<PlannedStep>) : PlanResult()
        data class Blocked(val reason: String) : PlanResult()
    }

    fun planElectricLock(model: SeekerModel, lock: Boolean): PlanResult {
        if (!model.hasGimbal) return PlanResult.Blocked("${model.displayName} 无云台框架，不支持电锁")
        val cmd = if (lock) AishengProtocol.CMD_FRAME_LOCK else AishengProtocol.CMD_FRAME_UNLOCK
        val desc = if (lock) "TX [0xE9] 框架电锁" else "TX [0x9E] 解除电锁"
        return PlanResult.Commands(listOf(PlannedStep(AishengProtocol.ControlFrame(cmd), 0L, desc)))
    }

    fun planToggleDetection(
        model: SeekerModel,
        currentlyDetecting: Boolean,
        currentlyAutoLocking: Boolean,
    ): PlanResult {
        if (!currentlyDetecting) {
            return PlanResult.Commands(
                listOf(
                    PlannedStep(
                        frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_RECOGNITION_ON),
                        delayBeforeMs = 0L,
                        description = "TX [0x3F] 开启目标检测",
                    )
                )
            )
        }
        val steps = mutableListOf<PlannedStep>()
        if (currentlyAutoLocking) {
            steps.add(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_LOCK_OFF),
                    delayBeforeMs = 0L,
                    description = "TX [0xF5] 联动关闭自动锁定",
                )
            )
        }
        steps.add(
            PlannedStep(
                frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_RECOGNITION_OFF),
                delayBeforeMs = if (steps.isEmpty()) 0L else model.discreteCooldownMs,
                description = "TX [0xF3] 关闭目标检测",
            )
        )
        return PlanResult.Commands(steps)
    }

    fun planToggleAutoLock(
        model: SeekerModel,
        currentlyAutoLocking: Boolean,
        currentlyDetecting: Boolean,
        electricLocked: Boolean,
    ): PlanResult {
        if (model.hasGimbal && electricLocked) {
            return PlanResult.Blocked("当前处于电锁态，请先点击「解除电锁 (0x9E)」")
        }
        if (currentlyAutoLocking) {
            return PlanResult.Commands(
                listOf(
                    PlannedStep(
                        frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_LOCK_OFF),
                        delayBeforeMs = 0L,
                        description = "TX [0xF5] 关闭目标自动锁定",
                    )
                )
            )
        }
        val steps = mutableListOf<PlannedStep>()
        if (!currentlyDetecting) {
            steps.add(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_RECOGNITION_ON),
                    delayBeforeMs = 0L,
                    description = "TX [0x3F] 联动前置开启目标检测",
                )
            )
        }
        steps.add(
            PlannedStep(
                frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_LOCK_ON),
                delayBeforeMs = if (steps.isEmpty()) 0L else model.discreteCooldownMs,
                description = "TX [0x5F] 开启目标自动锁定",
            )
        )
        return PlanResult.Commands(steps)
    }

    fun planSwitchLens(
        model: SeekerModel,
        currentLens: AishengProtocol.LensMode,
        targetLens: AishengProtocol.LensMode,
    ): PlanResult {
        if (!model.hasDualLens) return PlanResult.Blocked("${model.displayName} 为单定焦镜头，不支持长短焦切换")
        if (currentLens == targetLens) return PlanResult.Commands(emptyList())
        return PlanResult.Commands(
            listOf(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_DETECTOR_SWITCH),
                    delayBeforeMs = 0L,
                    description = "TX [0x53] 切换至${targetLens.label}",
                )
            )
        )
    }

    fun planSetAngles(
        model: SeekerModel,
        yawDeg: Float,
        pitchDeg: Float,
        electricLocked: Boolean,
    ): PlanResult {
        if (!model.hasGimbal) return PlanResult.Blocked("${model.displayName} 无云台，不支持角度设定")
        if (electricLocked) return PlanResult.Blocked("当前处于电锁态，请先解除电锁后再设定角度")
        val cyaw = model.clampYaw(yawDeg)
        val cpitch = model.clampPitch(pitchDeg)
        return PlanResult.Commands(
            listOf(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(
                        command = AishengProtocol.CMD_SPECIFIED_ANGLE,
                        p1 = (cyaw * 100f).roundToInt(),
                        p2 = (cpitch * 100f).roundToInt(),
                    ),
                    delayBeforeMs = 0L,
                    description = "TX [0x90] 俯仰=${"%.1f".format(cpitch)}° 偏航=${"%+.1f".format(cyaw)}°",
                )
            )
        )
    }

    fun planRecenter(model: SeekerModel, electricLocked: Boolean): PlanResult {
        if (!model.hasGimbal) return PlanResult.Blocked("${model.displayName} 无云台归中")
        if (electricLocked) return PlanResult.Blocked("当前处于电锁态，请先解除电锁后再归中")
        return PlanResult.Commands(
            listOf(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_RECENTER),
                    delayBeforeMs = 0L,
                    description = "TX [0x91] 框架归中 (0°/0°)",
                )
            )
        )
    }

    /**
     * 建连收到首帧遥测时的启动同步策略：
     * - 若导引头当前已处于跟踪锁定态（例如 App 热重连），不发送任何可能打断跟踪的指令；
     * - 若未在跟踪且处于电锁态，自动发送 0x9E 解除电锁；
     * - 若未在跟踪且当前镜头与本地记忆镜头不一致，发送 0x53 同步至上次关闭前的镜头
     *   （若刚发送过 0x9E，则等待 260ms 自检稳定期后再发 0x53）；
     * - 不自动下发 0x90 转动角度（角度仅回填输入框，待用户手动点击「设定」再下发）。
     */
    fun planStartupSync(
        model: SeekerModel,
        firstTelemetry: AishengProtocol.TelemetryFrame,
        desiredLens: AishengProtocol.LensMode,
    ): List<PlannedStep> {
        if (firstTelemetry.trackingValid) return emptyList()

        val steps = mutableListOf<PlannedStep>()
        var sentUnlock = false
        if (model.hasGimbal && firstTelemetry.isElectricLocked) {
            steps.add(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_UNLOCK),
                    delayBeforeMs = 0L,
                    description = "启动自动解除电锁 (0x9E)",
                )
            )
            sentUnlock = true
        }
        if (model.hasDualLens &&
            desiredLens != AishengProtocol.LensMode.UNKNOWN &&
            firstTelemetry.lensMode != AishengProtocol.LensMode.UNKNOWN &&
            firstTelemetry.lensMode != desiredLens
        ) {
            steps.add(
                PlannedStep(
                    frame = AishengProtocol.ControlFrame(AishengProtocol.CMD_DETECTOR_SWITCH),
                    delayBeforeMs = if (sentUnlock) 260L else model.discreteCooldownMs,
                    description = "启动同步上次镜头：${desiredLens.label} (0x53)",
                )
            )
        }
        return steps
    }
}
