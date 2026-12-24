package com.yunzhuo.station.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareStickMapperTest {

    private fun neutralChannels(size: Int = 16): IntArray = IntArray(size) { 1500 }

    @Test
    fun normalizeAxisRespectsDeadzoneAndInvalidRawValues() {
        assertEquals(0f, HardwareStickMapper.normalizeAxis(1500), 1e-5f)
        assertEquals(0f, HardwareStickMapper.normalizeAxis(1560), 1e-5f)
        assertEquals(0f, HardwareStickMapper.normalizeAxis(1440), 1e-5f)
        assertEquals(0f, HardwareStickMapper.normalizeAxis(0), 1e-5f)
        assertEquals(0f, HardwareStickMapper.normalizeAxis(3000), 1e-5f)

        assertEquals(1f, HardwareStickMapper.normalizeAxis(2000), 1e-5f)
        assertEquals(-1f, HardwareStickMapper.normalizeAxis(1000), 1e-5f)
        assertEquals(-1f, HardwareStickMapper.normalizeAxis(2000, invert = true), 1e-5f)
        assertEquals(1f, HardwareStickMapper.normalizeAxis(1000, invert = true), 1e-5f)

        // 死区外线性起跳，中点 (1560 + 2000) / 2 = 1780 应精确对应 0.5
        assertEquals(0.5f, HardwareStickMapper.normalizeAxis(1780), 1e-4f)
    }

    @Test
    fun stepGimbalIntegratesIncrementallyAndHoldsOnRelease() {
        val cfg = HardwareStickMapper.StickConfig(
            enabled = true,
            yawChannel = 13,
            pitchChannel = 14,
            maxSpeedDps = 45f,
        )
        val ch = neutralChannels()
        ch[12] = 2000 // CH13 满右 -> +45°/s
        ch[13] = 1780 // CH14 半仰 -> +22.5°/s

        val step1 = HardwareStickMapper.stepGimbal(
            currentYawDeg = 10f,
            currentPitchDeg = -20f,
            rawChannels = ch,
            dtSec = 0.1f,
            model = SeekerModel.D65,
            config = cfg,
            wasActive = false,
        )
        assertTrue(step1.active)
        assertFalse(step1.justReleased)
        assertEquals(14.5f, step1.yawDeg, 1e-3f)
        assertEquals(-17.75f, step1.pitchDeg, 1e-3f)

        // 松手回中后应停在最终角度不回弹，并触发一次 justReleased
        val release = HardwareStickMapper.stepGimbal(
            currentYawDeg = step1.yawDeg,
            currentPitchDeg = step1.pitchDeg,
            rawChannels = neutralChannels(),
            dtSec = 0.1f,
            model = SeekerModel.D65,
            config = cfg,
            wasActive = step1.active,
        )
        assertFalse(release.active)
        assertTrue(release.justReleased)
        assertEquals(14.5f, release.yawDeg, 1e-3f)
        assertEquals(-17.75f, release.pitchDeg, 1e-3f)

        // 继续保持中位时不再重复触发 justReleased
        val idle = HardwareStickMapper.stepGimbal(
            currentYawDeg = release.yawDeg,
            currentPitchDeg = release.pitchDeg,
            rawChannels = neutralChannels(),
            dtSec = 0.1f,
            model = SeekerModel.D65,
            config = cfg,
            wasActive = release.active,
        )
        assertFalse(idle.active)
        assertFalse(idle.justReleased)
    }

    @Test
    fun stepGimbalClampsModelLimitsAndLargeDt() {
        val cfg = HardwareStickMapper.StickConfig(
            yawChannel = 13,
            pitchChannel = 14,
            maxSpeedDps = 60f,
        )
        val ch = neutralChannels()
        ch[12] = 2000
        ch[13] = 1000

        // dt = 10s 应被截断为 MAX_STEP_DT_SEC (0.25s)，单步最多走 15°
        val clampedDt = HardwareStickMapper.stepGimbal(
            currentYawDeg = 0f,
            currentPitchDeg = 0f,
            rawChannels = ch,
            dtSec = 10f,
            model = SeekerModel.D75,
            config = cfg,
            wasActive = false,
        )
        assertEquals(15f, clampedDt.yawDeg, 1e-3f)
        assertEquals(-15f, clampedDt.pitchDeg, 1e-3f)

        // 接近 D75 机械限位（偏航 ±60°，俯仰 -80°..+30°）时被精确截断
        val atLimit = HardwareStickMapper.stepGimbal(
            currentYawDeg = 58f,
            currentPitchDeg = -78f,
            rawChannels = ch,
            dtSec = 0.2f,
            model = SeekerModel.D75,
            config = cfg,
            wasActive = true,
        )
        assertEquals(60f, atLimit.yawDeg, 1e-3f)
        assertEquals(-80f, atLimit.pitchDeg, 1e-3f)
    }

    @Test
    fun stepJielianCursorMapsDeflectionAndReleaseStop() {
        val cfg = HardwareStickMapper.StickConfig(yawChannel = 15, pitchChannel = 16, invertPitch = true)
        val ch = neutralChannels()
        ch[14] = 2000
        ch[15] = 2000 // invertPitch=true -> -100

        val move = HardwareStickMapper.stepJielianCursor(ch, cfg, wasActive = false)
        assertTrue(move.active)
        assertFalse(move.justReleased)
        assertEquals(100, move.dx)
        assertEquals(-100, move.dy)

        val stop = HardwareStickMapper.stepJielianCursor(neutralChannels(), cfg, wasActive = true)
        assertFalse(stop.active)
        assertTrue(stop.justReleased)
        assertEquals(0, stop.dx)
        assertEquals(0, stop.dy)
    }

    @Test
    fun outOfBoundsChannelsAreIgnoredSafely() {
        val cfg = HardwareStickMapper.StickConfig(yawChannel = 13, pitchChannel = 14)
        val shortArray = intArrayOf(1500, 1500, 1500, 1500)
        val res = HardwareStickMapper.stepGimbal(
            currentYawDeg = 5f,
            currentPitchDeg = -10f,
            rawChannels = shortArray,
            dtSec = 0.1f,
            model = SeekerModel.D65,
            config = cfg,
            wasActive = false,
        )
        assertFalse(res.active)
        assertEquals(5f, res.yawDeg, 1e-3f)
        assertEquals(-10f, res.pitchDeg, 1e-3f)
    }

    @Test
    fun detectActiveChannelsUsesBaselineToIgnoreStaticSwitches() {
        val baseline = neutralChannels()
        baseline[4] = 1000 // CH5 静态开关停在低位
        val current = baseline.copyOf()
        current[12] = 1880 // CH13 拨动 +380
        current[13] = 1320 // CH14 拨动 -180

        val active = HardwareStickMapper.detectActiveChannels(current, baseline)
        assertEquals(2, active.size)
        assertEquals(13, active[0].channel1Based)
        assertEquals(1880, active[0].rawValue)
        assertEquals(14, active[1].channel1Based)
        assertEquals(1320, active[1].rawValue)
    }
}
