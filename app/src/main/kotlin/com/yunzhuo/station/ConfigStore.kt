package com.yunzhuo.station

import android.content.Context
import com.yunzhuo.station.protocol.SeekerModel

/**
 * 持久化存储各导引头连接参数、运行模式（虚拟协议仿真 / 真实 TCP+RTSP）
 * 以及上次设定的俯仰角和偏航角记忆值。
 */
class ConfigStore(context: Context) {

    enum class RunMode(val id: String, val label: String) {
        VIRTUAL("virtual", "虚拟协议仿真"),
        REAL("real", "真实导引头 TCP+RTSP");

        companion object {
            fun fromId(id: String?): RunMode =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: VIRTUAL
        }
    }

    data class ModelConfig(
        val host: String,
        val port: Int,
        val rtspUrl: String,
        val rememberedPitchDeg: Float,
        val rememberedYawDeg: Float,
    )

    private val prefs = context.getSharedPreferences("yunzhuo_station_prefs", Context.MODE_PRIVATE)

    var activeModel: SeekerModel
        get() = SeekerModel.fromId(prefs.getString("active_model", BuildConfig.DEFAULT_MODEL))
        set(value) {
            prefs.edit().putString("active_model", value.id).apply()
        }

    var runMode: RunMode
        get() = RunMode.fromId(prefs.getString("run_mode", BuildConfig.DEFAULT_MODE))
        set(value) {
            prefs.edit().putString("run_mode", value.id).apply()
        }

    fun loadModelConfig(model: SeekerModel): ModelConfig {
        val defHost: String
        val defPort: Int
        val defRtsp: String
        val defPitch: Float
        val defYaw: Float
        when (model) {
            SeekerModel.D75 -> {
                defHost = BuildConfig.D75_HOST
                defPort = BuildConfig.D75_PORT
                defRtsp = BuildConfig.D75_RTSP
                defPitch = BuildConfig.D75_PITCH
                defYaw = BuildConfig.D75_YAW
            }
            SeekerModel.D65 -> {
                defHost = BuildConfig.D65_HOST
                defPort = BuildConfig.D65_PORT
                defRtsp = BuildConfig.D65_RTSP
                defPitch = BuildConfig.D65_PITCH
                defYaw = BuildConfig.D65_YAW
            }
            SeekerModel.JIELIAN -> {
                defHost = BuildConfig.JIELIAN_HOST
                defPort = BuildConfig.JIELIAN_PORT
                defRtsp = BuildConfig.JIELIAN_RTSP
                defPitch = 0f
                defYaw = 0f
            }
        }
        val prefix = model.id
        return ModelConfig(
            host = prefs.getString("${prefix}_host", defHost) ?: defHost,
            port = prefs.getInt("${prefix}_port", defPort).coerceIn(1, 65535),
            rtspUrl = prefs.getString("${prefix}_rtsp", defRtsp) ?: defRtsp,
            rememberedPitchDeg = model.clampPitch(prefs.getFloat("${prefix}_pitch", defPitch)),
            rememberedYawDeg = model.clampYaw(prefs.getFloat("${prefix}_yaw", defYaw)),
        )
    }

    fun saveConnection(model: SeekerModel, host: String, port: Int, rtspUrl: String) {
        val prefix = model.id
        prefs.edit()
            .putString("${prefix}_host", host.trim().ifEmpty { "192.168.8.2" })
            .putInt("${prefix}_port", port.coerceIn(1, 65535))
            .putString("${prefix}_rtsp", rtspUrl.trim().ifEmpty { "rtsp://192.168.8.2:554/H264Stream" })
            .apply()
    }

    fun saveRememberedAngles(model: SeekerModel, pitchDeg: Float, yawDeg: Float) {
        if (!model.hasGimbal) return
        val prefix = model.id
        prefs.edit()
            .putFloat("${prefix}_pitch", model.clampPitch(pitchDeg))
            .putFloat("${prefix}_yaw", model.clampYaw(yawDeg))
            .apply()
    }
}
