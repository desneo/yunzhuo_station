package com.yunzhuo.station

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.skydroid.rcsdk.KeyManager
import com.skydroid.rcsdk.RCSDKManager
import com.skydroid.rcsdk.SDKManagerCallBack
import com.skydroid.rcsdk.common.DeviceType
import com.skydroid.rcsdk.common.callback.CompletionCallbackWith
import com.skydroid.rcsdk.common.callback.KeyListener
import com.skydroid.rcsdk.common.error.SkyException
import com.skydroid.rcsdk.key.RemoteControllerKey

/**
 * 云卓遥控器（G16 / G 系列 / H 系列）物理通道采集控制器。
 *
 * 封装云卓官方 RCSDK（rcsdk-v1.9.2.aar）：
 * - 前台调用 start() 连接本机遥控器链路并按 100ms（10Hz）周期轮询 KeyChannels（H16 自动走 KeyH16Channels 监听）；
 * - 退后台调用 stop() 主动断开 RCSDKManager.disconnectRC()，释放云卓本机端口避免与「设备助手」冲突；
 * - 在非云卓设备或端口被其他应用占用时静默降级，绝不影响触摸虚拟摇杆、TCP 控制与 RTSP 视频播放。
 */
class SkydroidStickController(
    context: Context,
    private val onChannelsUpdated: (channels: IntArray, elapsedRealtimeMs: Long) -> Unit,
    private val onConnectionChanged: (connected: Boolean, deviceLabel: String, detail: String) -> Unit,
) {

    companion object {
        private const val TAG = "SkydroidStick"
        private const val POLL_INTERVAL_MS = 100L
        private const val IN_FLIGHT_STALE_MS = 1000L

        @Volatile
        private var sdkInitialized = false

        @Volatile
        private var activeOwner: SkydroidStickController? = null

        private val sdkCallbackForwarder = object : SDKManagerCallBack {
            override fun onRcConnected() {
                activeOwner?.handleRcConnected()
            }

            override fun onRcConnectFail(e: SkyException?) {
                activeOwner?.handleRcConnectFail(e)
            }

            override fun onRcDisconnect() {
                activeOwner?.handleRcDisconnected()
            }
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var isRcConnected: Boolean = false
        private set

    @Volatile
    var deviceLabel: String = "未知设备"
        private set

    @Volatile
    var statusDetail: String = "未连接"
        private set

    @Volatile
    var lastChannels: IntArray? = null
        private set

    private var started = false
    private var polling = false
    private var usingH16Listen = false
    private var pollInFlight = false
    private var pollRequestMs = 0L

    private val h16ChannelsListener = KeyListener<IntArray> { _, newValue ->
        if (!started || newValue == null || newValue.isEmpty()) return@KeyListener
        dispatchChannels(newValue)
    }

    private val pollCallback = object : CompletionCallbackWith<IntArray> {
        override fun onSuccess(value: IntArray?) {
            pollInFlight = false
            if (!started || value == null || value.isEmpty()) return
            dispatchChannels(value)
        }

        override fun onFailure(e: SkyException) {
            pollInFlight = false
            // 偶发轮询失败静默忽略，由下个周期继续采集
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started || !polling) return
            val now = SystemClock.elapsedRealtime()
            if (!pollInFlight || now - pollRequestMs >= IN_FLIGHT_STALE_MS) {
                pollInFlight = true
                pollRequestMs = now
                runCatching {
                    KeyManager.get(RemoteControllerKey.KeyChannels, pollCallback)
                }.onFailure {
                    pollInFlight = false
                }
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        activeOwner = this
        runCatching {
            if (!sdkInitialized) {
                RCSDKManager.initSDK(appContext, sdkCallbackForwarder)
                RCSDKManager.setMainThreadCallBack(true)
                sdkInitialized = true
            }
            deviceLabel = queryDeviceTypeLabel()
            statusDetail = "正在连接遥控器..."
            Log.i(TAG, "连接云卓遥控器 SDK，识别设备=$deviceLabel")
            RCSDKManager.connectToRC()
        }.onFailure { err ->
            isRcConnected = false
            statusDetail = "遥控器 SDK 不可用（已静默降级）"
            Log.w(TAG, "初始化/连接云卓 RCSDK 失败，已静默降级: ${err.message}")
            onConnectionChanged(false, deviceLabel, statusDetail)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        stopChannelCapture()
        if (activeOwner === this) {
            activeOwner = null
        }
        isRcConnected = false
        statusDetail = "已断开"
        runCatching {
            RCSDKManager.disconnectRC()
        }.onFailure { err ->
            Log.w(TAG, "断开云卓 RCSDK 异常: ${err.message}")
        }
    }

    private fun handleRcConnected() {
        mainHandler.post {
            if (!started) return@post
            isRcConnected = true
            deviceLabel = queryDeviceTypeLabel()
            statusDetail = "已连接 ($deviceLabel)"
            Log.i(TAG, "云卓遥控器连接成功: $deviceLabel")
            onConnectionChanged(true, deviceLabel, statusDetail)
            startChannelCapture()
        }
    }

    private fun handleRcConnectFail(e: SkyException?) {
        mainHandler.post {
            if (!started) return@post
            isRcConnected = false
            stopChannelCapture()
            deviceLabel = queryDeviceTypeLabel()
            statusDetail = "未连接（请关闭云卓设备助手）"
            Log.w(TAG, "云卓遥控器连接失败 ($deviceLabel): $e")
            onConnectionChanged(false, deviceLabel, statusDetail)
        }
    }

    private fun handleRcDisconnected() {
        mainHandler.post {
            if (!started) return@post
            isRcConnected = false
            stopChannelCapture()
            statusDetail = "连接已断开"
            Log.i(TAG, "云卓遥控器连接已断开")
            onConnectionChanged(false, deviceLabel, statusDetail)
        }
    }

    private fun startChannelCapture() {
        stopChannelCapture()
        val devType = runCatching { RCSDKManager.getDeviceType() }.getOrNull()
        if (devType == DeviceType.H16) {
            usingH16Listen = true
            runCatching {
                KeyManager.listen(RemoteControllerKey.KeyH16Channels, h16ChannelsListener)
            }.onFailure { err ->
                usingH16Listen = false
                Log.w(TAG, "监听 KeyH16Channels 失败: ${err.message}")
            }
        } else {
            polling = true
            pollInFlight = false
            mainHandler.post(pollRunnable)
        }
    }

    private fun stopChannelCapture() {
        polling = false
        pollInFlight = false
        mainHandler.removeCallbacks(pollRunnable)
        if (usingH16Listen) {
            usingH16Listen = false
            runCatching { KeyManager.cancelListen(h16ChannelsListener) }
        }
    }

    private fun dispatchChannels(raw: IntArray) {
        val copy = raw.copyOf()
        lastChannels = copy
        val now = SystemClock.elapsedRealtime()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onChannelsUpdated(copy, now)
        } else {
            mainHandler.post {
                if (started) onChannelsUpdated(copy, now)
            }
        }
    }

    private fun queryDeviceTypeLabel(): String =
        runCatching { RCSDKManager.getDeviceType()?.name ?: "UNKNOWN" }.getOrDefault("UNKNOWN")
}
