package com.yunzhuo.station.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndEngineTest {

    @Test
    fun controlFrameRoundTripAndChecksum() {
        val raw = AishengProtocol.encodeAngleCommand(yawDeg = -12.34f, pitchDeg = -45.67f, timestampMs = 123456L)
        assertEquals(45, raw.size)
        assertEquals(0xAA.toByte(), raw[0])
        assertEquals(0x55.toByte(), raw[1])
        assertEquals(0x2D.toByte(), raw[2])
        assertEquals(AishengProtocol.checksum(raw, 3, 44), raw[44])

        val decoded = AishengProtocol.decodeControlFrame(raw)
        assertEquals(AishengProtocol.CMD_SPECIFIED_ANGLE, decoded.command)
        assertEquals(-1234, decoded.p1)
        assertEquals(-4567, decoded.p2)
        assertEquals(123456L, decoded.timestampMs)
    }

    @Test
    fun telemetryStreamParserHandlesNoiseFragmentationAndStickyFrames() {
        val engine = VirtualSeekerEngine(SeekerModel.D75, initialLens = AishengProtocol.LensMode.TELE)
        val f1 = engine.stepAndEncodeTelemetry(20L)
        val f2 = engine.stepAndEncodeTelemetry(20L)

        val noisy = ByteArray(5 + f1.size + 3 + f2.size)
        noisy[0] = 0x11; noisy[1] = 0x55; noisy[2] = 0xAA.toByte(); noisy[3] = 0x99.toByte(); noisy[4] = 0x00
        f1.copyInto(noisy, destinationOffset = 5)
        noisy[5 + f1.size] = 0xFF.toByte()
        noisy[5 + f1.size + 1] = 0x55
        noisy[5 + f1.size + 2] = 0x00
        f2.copyInto(noisy, destinationOffset = 5 + f1.size + 3)

        val parser = AishengProtocol.TelemetryStreamParser()
        val out = mutableListOf<AishengProtocol.TelemetryFrame>()
        var offset = 0
        while (offset < noisy.size) {
            val len = minOf(19, noisy.size - offset)
            out += parser.feed(noisy.copyOfRange(offset, offset + len))
            offset += len
        }
        assertEquals(2, out.size)
        assertEquals("192.168.8.2", out[0].deviceIp)
        assertFalse(out[0].isElectricLocked)
        assertEquals(AishengProtocol.LensMode.TELE, out[0].lensMode)
    }

    @Test
    fun xyPadPiecewiseMappingCentersAndClamps() {
        val (y0, p0) = SeekerModel.D75.normToAngles(0f, 0f)
        assertEquals(0f, y0, 1e-4f)
        assertEquals(0f, p0, 1e-4f)

        val (yMax, pMax) = SeekerModel.D75.normToAngles(1f, 1f)
        assertEquals(60f, yMax, 1e-3f)
        assertEquals(30f, pMax, 1e-3f)

        val (yMin, pMin) = SeekerModel.D75.normToAngles(-1f, -1f)
        assertEquals(-60f, yMin, 1e-3f)
        assertEquals(-80f, pMin, 1e-3f)

        val (nx, ny) = SeekerModel.D65.anglesToNorm(yawDeg = 55f, pitchDeg = -42.5f)
        assertEquals(0.5f, nx, 1e-3f)
        assertEquals(-0.5f, ny, 1e-3f)

        // 长方形摇杆支持四角独立满行程映射
        val (cx, cy) = SeekerModel.D75.anglesToNorm(yawDeg = 60f, pitchDeg = -80f)
        assertEquals(1f, cx, 1e-3f)
        assertEquals(-1f, cy, 1e-3f)
    }

    @Test
    fun iniCodecParsesCommentsSectionsAndLens() {
        val raw = """
            # 注释行
            ; 另一注释行
            [app]
            active_model = d65
            run_mode = real

            [d65]
            lens = tele
            pitch = -22.5
            yaw = 10.0
        """.trimIndent()
        val parsed = IniCodec.parse(raw)
        assertEquals("d65", parsed["app"]?.get("active_model"))
        assertEquals("real", parsed["app"]?.get("run_mode"))
        assertEquals(AishengProtocol.LensMode.TELE, IniCodec.parseLens(parsed["d65"]?.get("lens")))
        assertEquals("tele", IniCodec.formatLens(AishengProtocol.LensMode.TELE))
        assertEquals("wide", IniCodec.formatLens(AishengProtocol.LensMode.WIDE))
        assertEquals(-22.5f, parsed["d65"]?.get("pitch")?.toFloat() ?: 0f, 1e-4f)
    }

    @Test
    fun plannerEnforcesLinkageCapabilitiesAndStartupSync() {
        // 未开检测时开启自动锁定 -> 自动前置 0x3F 再发 0x5F
        val linkOn = SeekerCommandPlanner.planToggleAutoLock(
            model = SeekerModel.D75,
            currentlyAutoLocking = false,
            currentlyDetecting = false,
            electricLocked = false,
        ) as SeekerCommandPlanner.PlanResult.Commands
        assertEquals(2, linkOn.steps.size)
        assertEquals(AishengProtocol.CMD_AUTO_RECOGNITION_ON, linkOn.steps[0].frame.command)
        assertEquals(AishengProtocol.CMD_AUTO_LOCK_ON, linkOn.steps[1].frame.command)
        assertEquals(SeekerModel.D75.discreteCooldownMs, linkOn.steps[1].delayBeforeMs)

        // 开启自动锁定时关闭检测 -> 先发 0xF5 再发 0xF3
        val linkOff = SeekerCommandPlanner.planToggleDetection(
            model = SeekerModel.D65,
            currentlyDetecting = true,
            currentlyAutoLocking = true,
        ) as SeekerCommandPlanner.PlanResult.Commands
        assertEquals(2, linkOff.steps.size)
        assertEquals(AishengProtocol.CMD_AUTO_LOCK_OFF, linkOff.steps[0].frame.command)
        assertEquals(AishengProtocol.CMD_AUTO_RECOGNITION_OFF, linkOff.steps[1].frame.command)

        // 电锁态拦截设定角度
        val blockedLock = SeekerCommandPlanner.planSetAngles(SeekerModel.D75, 10f, -15f, electricLocked = true)
        assertTrue(blockedLock is SeekerCommandPlanner.PlanResult.Blocked)

        // 捷联 A2416A 拦截镜头切换与角度设定
        assertTrue(SeekerCommandPlanner.planSwitchLens(SeekerModel.JIELIAN, AishengProtocol.LensMode.WIDE, AishengProtocol.LensMode.TELE) is SeekerCommandPlanner.PlanResult.Blocked)
        assertTrue(SeekerCommandPlanner.planSetAngles(SeekerModel.JIELIAN, 0f, -10f, electricLocked = false) is SeekerCommandPlanner.PlanResult.Blocked)

        // 启动同步：首帧处于电锁且镜头为短焦、本地记忆为长焦 -> 自动发 0x9E 后隔 260ms 发 0x53
        val lockedWideFrame = sampleTelemetry(tracking = false, electricLocked = true, lens = AishengProtocol.LensMode.WIDE)
        val startupSync = SeekerCommandPlanner.planStartupSync(SeekerModel.D75, lockedWideFrame, AishengProtocol.LensMode.TELE)
        assertEquals(2, startupSync.size)
        assertEquals(AishengProtocol.CMD_FRAME_UNLOCK, startupSync[0].frame.command)
        assertEquals(AishengProtocol.CMD_DETECTOR_SWITCH, startupSync[1].frame.command)
        assertEquals(260L, startupSync[1].delayBeforeMs)

        // 热重连保护：首帧已在跟踪 -> 不发任何指令以免打断跟踪
        val trackingFrame = sampleTelemetry(tracking = true, electricLocked = false, lens = AishengProtocol.LensMode.WIDE)
        assertTrue(SeekerCommandPlanner.planStartupSync(SeekerModel.D75, trackingFrame, AishengProtocol.LensMode.TELE).isEmpty())
    }

    @Test
    fun virtualEngineStartsUnlockedWithRememberedLensAndHandlesLifecycle() {
        val engine = VirtualSeekerEngine(SeekerModel.D75, initialLens = AishengProtocol.LensMode.TELE)
        val initial = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(20L))
        assertFalse(initial.isElectricLocked)
        assertEquals(AishengProtocol.LensMode.TELE, initial.lensMode)

        // 初始未电锁即可直接指定角度 (-20°, +18°)
        assertTrue(engine.onControlBytes(AishengProtocol.encodeAngleCommand(yawDeg = 18f, pitchDeg = -20f)))
        repeat(40) { engine.stepAndEncodeTelemetry(20L) }
        val reached = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(20L))
        assertEquals(18f, reached.yawDeg, 0.2f)
        assertEquals(-20f, reached.pitchDeg, 0.2f)

        // 镜头切换 0x53: 长焦 -> 短焦
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_DETECTOR_SWITCH))))
        val wideTel = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(20L))
        assertEquals(AishengProtocol.LensMode.WIDE, wideTel.lensMode)

        // 归中并开启检测(0x3F) + 自动锁定(0x5F)
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_RECENTER))))
        repeat(30) { engine.stepAndEncodeTelemetry(20L) }
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_RECOGNITION_ON))))
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_AUTO_LOCK_ON))))
        val tracked = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(20L))
        assertTrue(tracked.detectionEnabled)
        assertTrue(tracked.autoLockEnabled)
        assertTrue(tracked.trackingValid)
        assertTrue(tracked.detectedTargetCount >= 1)

        // 手动进入电锁 0xE9 -> 停止跟踪且拒收 0x90
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_LOCK))))
        val relocked = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(20L))
        assertTrue(relocked.isElectricLocked)
        assertFalse(relocked.trackingValid)
        assertFalse(engine.onControlBytes(AishengProtocol.encodeAngleCommand(5f, -5f)))

        // 发送 0x9E 解锁 -> 经过 200ms 自检稳定期后恢复自稳
        assertTrue(engine.onControlBytes(AishengProtocol.encodeControlFrame(AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_UNLOCK))))
        val midTel = AishengProtocol.decodeTelemetryFrame(engine.stepAndEncodeTelemetry(100L))
        assertEquals(3, midTel.selfCheck)
        assertFalse(midTel.isElectricLocked)
    }

    private fun sampleTelemetry(
        tracking: Boolean,
        electricLocked: Boolean,
        lens: AishengProtocol.LensMode,
    ): AishengProtocol.TelemetryFrame {
        val work = ((lens.bits and 0x03) shl 3) or (if (tracking) 0x01 else 0x00)
        val servo = if (electricLocked) AishengProtocol.ServoState.ELECTRIC_LOCK else AishengProtocol.ServoState.STABILIZED
        return AishengProtocol.TelemetryFrame(
            selfCheck = 1,
            workStatus = work,
            pitchDeg = 0f,
            yawDeg = 0f,
            gateX = 960,
            gateY = 540,
            gyroPitchRateDps = 0f,
            gyroYawRateDps = 0f,
            pitchOffsetDeg = 0f,
            yawOffsetDeg = 0f,
            trackConfidence = if (tracking) 25.5f else 0f,
            losPitchRateDps = 0f,
            losYawRateDps = 0f,
            statusControl1 = (servo.code and 0x07) shl 5,
            autonomousState = 0,
            targets = emptyList(),
            statusControl2 = 0x01,
            gateWidth = 0,
            gateHeight = 0,
            trackTargetType = 0,
            ipSegment = 8,
            ipHost = 2,
            deviceTimestampMs = 1000L,
        )
    }
}
