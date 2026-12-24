package com.yunzhuo.station

import android.content.Context
import com.yunzhuo.station.protocol.AishengProtocol
import com.yunzhuo.station.protocol.HardwareStickMapper
import com.yunzhuo.station.protocol.IniCodec
import com.yunzhuo.station.protocol.SeekerModel
import java.io.File
import java.util.Locale

/**
 * 基于本地标准 INI 文件（station_state.ini）的配置与状态持久化仓库。
 *
 * 存放于应用外部专属目录（/sdcard/Android/data/com.yunzhuo.station/files/station_state.ini），
 * 无需申请存储权限，可直接通过 MTP 或 adb pull/push 查看与修改。
 * 写入采用临时文件原子替换，防止异常断电损坏配置。
 */
class ConfigStore(context: Context) {

    enum class RunMode(val id: String, val label: String) {
        VIRTUAL("virtual", "虚拟协议仿真"),
        REAL("real", "真实导引头 TCP+RTSP");

        companion object {
            fun fromId(id: String?): RunMode =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: REAL
        }
    }

    enum class RtspTransport(val id: String, val label: String) {
        AUTO("auto", "自动（优先 UDP）"),
        UDP("udp", "强制 UDP"),
        TCP("tcp", "强制 TCP");

        companion object {
            fun fromId(id: String?): RtspTransport =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }

    data class ModelConfig(
        val host: String,
        val port: Int,
        val rtspUrl: String,
        val rememberedLens: AishengProtocol.LensMode,
        val rememberedPitchDeg: Float,
        val rememberedYawDeg: Float,
    )

    val iniFile: File = run {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        baseDir.mkdirs()
        File(baseDir, "station_state.ini")
    }

    private var activeModelCache: SeekerModel = SeekerModel.fromId(BuildConfig.DEFAULT_MODEL)
    private var runModeCache: RunMode = RunMode.fromId(BuildConfig.DEFAULT_MODE)
    private var rtspTransportCache: RtspTransport = RtspTransport.fromId(BuildConfig.DEFAULT_RTSP_TRANSPORT)
    private var stickConfigCache: HardwareStickMapper.StickConfig = defaultStickConfig()
    private val modelConfigs = linkedMapOf<SeekerModel, ModelConfig>()

    init {
        loadFromDiskOrInitialize()
    }

    var activeModel: SeekerModel
        @Synchronized get() = activeModelCache
        @Synchronized set(value) {
            if (activeModelCache == value) return
            activeModelCache = value
            persistLocked()
        }

    var runMode: RunMode
        @Synchronized get() = runModeCache
        @Synchronized set(value) {
            if (runModeCache == value) return
            runModeCache = value
            persistLocked()
        }

    var rtspTransport: RtspTransport
        @Synchronized get() = rtspTransportCache
        @Synchronized set(value) {
            if (rtspTransportCache == value) return
            rtspTransportCache = value
            persistLocked()
        }

    var stickConfig: HardwareStickMapper.StickConfig
        @Synchronized get() = stickConfigCache
        @Synchronized set(value) {
            val sanitized = value.sanitized()
            if (stickConfigCache == sanitized) return
            stickConfigCache = sanitized
            persistLocked()
        }

    @Synchronized
    fun loadModelConfig(model: SeekerModel): ModelConfig =
        modelConfigs[model] ?: defaultModelConfig(model)

    @Synchronized
    fun saveConnection(model: SeekerModel, host: String, port: Int, rtspUrl: String) {
        val prev = loadModelConfig(model)
        modelConfigs[model] = prev.copy(
            host = host.trim().ifEmpty { prev.host },
            port = port.coerceIn(1, 65535),
            rtspUrl = rtspUrl.trim().ifEmpty { prev.rtspUrl },
        )
        persistLocked()
    }

    @Synchronized
    fun saveRememberedLens(model: SeekerModel, lens: AishengProtocol.LensMode) {
        if (!model.hasDualLens || lens == AishengProtocol.LensMode.UNKNOWN) return
        val prev = loadModelConfig(model)
        if (prev.rememberedLens == lens) return
        modelConfigs[model] = prev.copy(rememberedLens = lens)
        persistLocked()
    }

    @Synchronized
    fun saveRememberedAngles(model: SeekerModel, pitchDeg: Float, yawDeg: Float) {
        if (!model.hasGimbal) return
        val clampedPitch = model.clampPitch(pitchDeg)
        val clampedYaw = model.clampYaw(yawDeg)
        val prev = loadModelConfig(model)
        modelConfigs[model] = prev.copy(
            rememberedPitchDeg = clampedPitch,
            rememberedYawDeg = clampedYaw,
        )
        persistLocked()
    }

    @Synchronized
    private fun loadFromDiskOrInitialize() {
        for (m in SeekerModel.entries) {
            modelConfigs[m] = defaultModelConfig(m)
        }
        if (!iniFile.exists()) {
            persistLocked()
            return
        }
        val parsed = runCatching { IniCodec.parse(iniFile.readText(Charsets.UTF_8)) }.getOrNull()
        if (parsed == null) {
            persistLocked()
            return
        }
        parsed["app"]?.let { app ->
            activeModelCache = SeekerModel.fromId(app["active_model"] ?: BuildConfig.DEFAULT_MODEL)
            runModeCache = RunMode.fromId(app["run_mode"] ?: BuildConfig.DEFAULT_MODE)
            rtspTransportCache = RtspTransport.fromId(app["rtsp_transport"] ?: BuildConfig.DEFAULT_RTSP_TRANSPORT)
        }
        val defStick = defaultStickConfig()
        parsed["rc_stick"]?.let { rc ->
            stickConfigCache = HardwareStickMapper.StickConfig(
                enabled = rc["enabled"]?.trim()?.lowercase(Locale.US)?.toBooleanStrictOrNull() ?: defStick.enabled,
                yawChannel = rc["yaw_channel"]?.toIntOrNull() ?: defStick.yawChannel,
                pitchChannel = rc["pitch_channel"]?.toIntOrNull() ?: defStick.pitchChannel,
                invertYaw = rc["invert_yaw"]?.trim()?.lowercase(Locale.US)?.toBooleanStrictOrNull() ?: defStick.invertYaw,
                invertPitch = rc["invert_pitch"]?.trim()?.lowercase(Locale.US)?.toBooleanStrictOrNull() ?: defStick.invertPitch,
                deadzone = rc["deadzone"]?.toIntOrNull() ?: defStick.deadzone,
                maxSpeedDps = rc["max_speed_dps"]?.toFloatOrNull() ?: defStick.maxSpeedDps,
            ).sanitized()
        } ?: run {
            stickConfigCache = defStick
        }
        for (m in SeekerModel.entries) {
            val sec = parsed[m.id] ?: continue
            val def = defaultModelConfig(m)
            val host = sec["host"]?.takeIf { it.isNotBlank() } ?: def.host
            val port = sec["port"]?.toIntOrNull()?.coerceIn(1, 65535) ?: def.port
            val rtsp = sec["rtsp_url"]?.takeIf { it.isNotBlank() } ?: def.rtspUrl
            val lens = if (m.hasDualLens) IniCodec.parseLens(sec["lens"]) else AishengProtocol.LensMode.WIDE
            val pitch = m.clampPitch(sec["pitch"]?.toFloatOrNull() ?: def.rememberedPitchDeg)
            val yaw = m.clampYaw(sec["yaw"]?.toFloatOrNull() ?: def.rememberedYawDeg)
            modelConfigs[m] = ModelConfig(
                host = host,
                port = port,
                rtspUrl = rtsp,
                rememberedLens = lens,
                rememberedPitchDeg = pitch,
                rememberedYawDeg = yaw,
            )
        }
    }

    private fun defaultStickConfig(): HardwareStickMapper.StickConfig =
        HardwareStickMapper.StickConfig(
            enabled = BuildConfig.RC_STICK_ENABLED,
            yawChannel = BuildConfig.RC_STICK_YAW_CHANNEL,
            pitchChannel = BuildConfig.RC_STICK_PITCH_CHANNEL,
            invertYaw = BuildConfig.RC_STICK_INVERT_YAW,
            invertPitch = BuildConfig.RC_STICK_INVERT_PITCH,
            deadzone = BuildConfig.RC_STICK_DEADZONE,
            maxSpeedDps = BuildConfig.RC_STICK_MAX_SPEED_DPS,
        ).sanitized()

    private fun defaultModelConfig(model: SeekerModel): ModelConfig = when (model) {
        SeekerModel.D75 -> ModelConfig(
            host = BuildConfig.D75_HOST,
            port = BuildConfig.D75_PORT,
            rtspUrl = BuildConfig.D75_RTSP,
            rememberedLens = IniCodec.parseLens(BuildConfig.D75_LENS),
            rememberedPitchDeg = model.clampPitch(BuildConfig.D75_PITCH),
            rememberedYawDeg = model.clampYaw(BuildConfig.D75_YAW),
        )
        SeekerModel.D65 -> ModelConfig(
            host = BuildConfig.D65_HOST,
            port = BuildConfig.D65_PORT,
            rtspUrl = BuildConfig.D65_RTSP,
            rememberedLens = IniCodec.parseLens(BuildConfig.D65_LENS),
            rememberedPitchDeg = model.clampPitch(BuildConfig.D65_PITCH),
            rememberedYawDeg = model.clampYaw(BuildConfig.D65_YAW),
        )
        SeekerModel.JIELIAN -> ModelConfig(
            host = BuildConfig.JIELIAN_HOST,
            port = BuildConfig.JIELIAN_PORT,
            rtspUrl = BuildConfig.JIELIAN_RTSP,
            rememberedLens = AishengProtocol.LensMode.WIDE,
            rememberedPitchDeg = 0f,
            rememberedYawDeg = 0f,
        )
    }

    private fun persistLocked() {
        val d75 = loadModelConfig(SeekerModel.D75)
        val d65 = loadModelConfig(SeekerModel.D65)
        val jl = loadModelConfig(SeekerModel.JIELIAN)
        val text = buildString {
            appendLine("# 云卓 G16 导引头控制软件运行期配置文件（自动维护，可直接编辑）")
            appendLine("# 每次切换型号、切换长短焦、设定角度或修改连接设置时自动原子保存")
            appendLine()
            appendLine("[app]")
            appendLine("# 上次选中的导引头型号：d65 | jielian | d75")
            appendLine("active_model = ${activeModelCache.id}")
            appendLine("# 运行模式：virtual（虚拟协议仿真） | real（真实 TCP + RTSP）")
            appendLine("run_mode = ${runModeCache.id}")
            appendLine("# RTSP 传输协议：auto（优先 UDP，不支持时自动切 TCP） | udp | tcp")
            appendLine("rtsp_transport = ${rtspTransportCache.id}")
            appendLine()
            appendLine("[d65]")
            appendLine("# 艾晟 D65 TCP 控制地址与 RTSP 视频流地址")
            appendLine("host = ${d65.host}")
            appendLine("port = ${d65.port}")
            appendLine("rtsp_url = ${d65.rtspUrl}")
            appendLine("# 上次关闭前使用的镜头：wide（短焦） | tele（长焦）")
            appendLine("lens = ${IniCodec.formatLens(d65.rememberedLens)}")
            appendLine("# 上次保存的俯仰角与偏航角（度，启动时自动回填）")
            appendLine("pitch = ${String.format(Locale.US, "%.1f", d65.rememberedPitchDeg)}")
            appendLine("yaw = ${String.format(Locale.US, "%.1f", d65.rememberedYawDeg)}")
            appendLine()
            appendLine("[jielian]")
            appendLine("# 捷联 A2416A TCP 控制地址与 RTSP 视频流地址（无云台/单定焦）")
            appendLine("host = ${jl.host}")
            appendLine("port = ${jl.port}")
            appendLine("rtsp_url = ${jl.rtspUrl}")
            appendLine()
            appendLine("[d75]")
            appendLine("# 艾晟 D75 TCP 控制地址与 RTSP 视频流地址")
            appendLine("host = ${d75.host}")
            appendLine("port = ${d75.port}")
            appendLine("rtsp_url = ${d75.rtspUrl}")
            appendLine("# 上次关闭前使用的镜头：wide（短焦） | tele（长焦）")
            appendLine("lens = ${IniCodec.formatLens(d75.rememberedLens)}")
            appendLine("# 上次保存的俯仰角与偏航角（度，启动时自动回填）")
            appendLine("pitch = ${String.format(Locale.US, "%.1f", d75.rememberedPitchDeg)}")
            appendLine("yaw = ${String.format(Locale.US, "%.1f", d75.rememberedYawDeg)}")
            appendLine()
            appendLine("[rc_stick]")
            appendLine("# 云卓 G16 物理小摇杆（X3/Y3）联动控制配置")
            appendLine("enabled = ${stickConfigCache.enabled}")
            appendLine("yaw_channel = ${stickConfigCache.yawChannel}")
            appendLine("pitch_channel = ${stickConfigCache.pitchChannel}")
            appendLine("invert_yaw = ${stickConfigCache.invertYaw}")
            appendLine("invert_pitch = ${stickConfigCache.invertPitch}")
            appendLine("deadzone = ${stickConfigCache.deadzone}")
            appendLine("max_speed_dps = ${String.format(Locale.US, "%.1f", stickConfigCache.maxSpeedDps)}")
        }
        runCatching {
            val tmp = File(iniFile.parentFile, "${iniFile.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(iniFile)) {
                iniFile.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
