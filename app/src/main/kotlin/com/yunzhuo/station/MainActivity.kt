package com.yunzhuo.station

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.yunzhuo.station.protocol.AishengProtocol
import com.yunzhuo.station.protocol.HardwareStickMapper
import com.yunzhuo.station.protocol.SeekerCommandPlanner
import com.yunzhuo.station.protocol.SeekerModel
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 云卓 G16 横屏导引头控制主界面（大视野就近反馈 HUD 版）：
 * - 支持艾晟 D75 / 艾晟 D65 / 捷联 A2416A 三款导引头
 * - 全屏 16:9 RTSP 视频铺底（无真机时自动切换内置 45B/104B 虚拟协议仿真与模拟视频）
 * - 左下角紧贴双行操控按钮上方显式展示检测/跟踪/电锁三大状态
 * - 底边居中超薄双轴记忆设定条（同时设置俯仰角与偏航角并持久化记忆）
 * - 右下角紧贴无回弹圆形二维摇杆上方实时展示俯仰/偏航角度读数
 */
class MainActivity : AppCompatActivity() {

    private lateinit var configStore: ConfigStore
    private lateinit var rtspSurfaceView: AspectRatioSurfaceView
    private lateinit var virtualVideoView: VirtualVideoView
    private lateinit var rtspController: RtspPlayerController
    private lateinit var stickController: SkydroidStickController

    // 顶部角落胶囊 + 右侧整屏录屏按钮
    private lateinit var tabD75: TextView
    private lateinit var tabD65: TextView
    private lateinit var tabJielian: TextView
    private lateinit var txtLinkBadge: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnRecord: View
    private lateinit var viewRecordIcon: View
    private lateinit var txtRecordLabel: TextView
    private lateinit var txtToastBar: TextView

    // 左下角状态胶囊 + 双行按钮簇
    private lateinit var dotDetect: View
    private lateinit var txtDetectStatus: TextView
    private lateinit var dotTrack: View
    private lateinit var txtTrackStatus: TextView
    private lateinit var dotLock: View
    private lateinit var txtLockStatus: TextView
    private lateinit var btnElockToggle: TextView
    private lateinit var btnWide: TextView
    private lateinit var btnTele: TextView
    private lateinit var btnDetect: TextView
    private lateinit var btnAutoLock: TextView
    private lateinit var btnCancelTrack: TextView

    // 底边居中双轴角度记忆设定
    private lateinit var dockBottomCenter: View
    private lateinit var editPitch: EditText
    private lateinit var editYaw: EditText
    private lateinit var btnApplyAngles: View
    private lateinit var txtMemHint: TextView

    // 右下角实时角度胶囊 + 无回弹二维摇杆 + 归中实体按钮
    private lateinit var txtTelPitch: TextView
    private lateinit var txtTelYaw: TextView
    private lateinit var xyPadView: NonSpringXyPadView
    private lateinit var btnRecenter: TextView
    private lateinit var btnCursorLock: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var transport: SeekerTransport? = null
    private var activeModel: SeekerModel = SeekerModel.D65
    private var runMode: ConfigStore.RunMode = ConfigStore.RunMode.REAL
    private var rtspTransport: ConfigStore.RtspTransport = ConfigStore.RtspTransport.AUTO
    private var stickConfig: HardwareStickMapper.StickConfig = HardwareStickMapper.StickConfig()
    private var sessionGeneration: Long = 0L
    private var lastReportedConnected: Boolean? = null
    private var startupSyncDoneForSession: Boolean = false

    private var latestTelemetry: AishengProtocol.TelemetryFrame? = null
    private var latestVideoStats: RtspPlayerController.VideoStats? = null
    private var linkConnected: Boolean = false
    private var telemetryHz: Int = 0

    // 触摸虚拟摇杆、底中角度设定、归中按钮与硬件 X3/Y3 共享的统一云台目标角
    private var targetYawDeg: Float = 0f
    private var targetPitchDeg: Float = 0f
    private var targetAnglesSyncedWithTelemetry: Boolean = false

    private var lastPadTxMs: Long = 0L
    private var lastJielianNormX: Float = 0f
    private var lastJielianNormY: Float = 0f

    private var hardwareStickActive: Boolean = false
    private var lastStickSampleMs: Long = 0L
    private var lastStickTxMs: Long = 0L
    private var lastStickLockToastMs: Long = 0L
    private var settingsDialogChannelObserver: ((IntArray) -> Unit)? = null
    private var settingsDialogRcStatusObserver: ((Boolean, String) -> Unit)? = null

    private val hideToastRunnable = Runnable {
        txtToastBar.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { txtToastBar.visibility = View.GONE }
            .start()
    }

    private val virtualRenderLoop = object : Runnable {
        override fun run() {
            if (runMode == ConfigStore.RunMode.VIRTUAL) {
                virtualVideoView.updateSnapshot(transport?.virtualSceneSnapshot())
                mainHandler.postDelayed(this, 33L)
            }
        }
    }

    private val recordTimerRunnable = object : Runnable {
        override fun run() {
            if (ScreenRecordService.isRecording) {
                updateRecordButtonUi()
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_START
                putExtra(ScreenRecordService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenRecordService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenRecordService.EXTRA_MODEL_TAG, activeModel.id)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            showToast("已取消录屏授权")
        }
    }

    private val recordStateListener = object : ScreenRecordService.StateListener {
        override fun onRecordingStarted(startElapsedMs: Long, fileName: String) {
            updateRecordButtonUi()
            mainHandler.removeCallbacks(recordTimerRunnable)
            mainHandler.post(recordTimerRunnable)
            showToast("开始录屏：$fileName")
        }

        override fun onRecordingStopped(savedFileName: String?) {
            mainHandler.removeCallbacks(recordTimerRunnable)
            updateRecordButtonUi()
            if (savedFileName != null) {
                showToast("录屏已保存：Movies/YunzhuoStation/$savedFileName")
            } else {
                showToast("录屏已停止")
            }
        }

        override fun onRecordingError(message: String) {
            mainHandler.removeCallbacks(recordTimerRunnable)
            updateRecordButtonUi()
            showToast(message)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        configStore = ConfigStore(this)
        activeModel = configStore.activeModel
        runMode = configStore.runMode
        rtspTransport = configStore.rtspTransport
        stickConfig = configStore.stickConfig

        bindViews()
        rtspController = RtspPlayerController(
            surfaceView = rtspSurfaceView,
            onStatusChanged = { status -> mainHandler.post { showToast(status) } },
            onVideoStats = { stats ->
                latestVideoStats = stats
                updateLinkBadge()
            },
        )
        stickController = SkydroidStickController(
            context = this,
            onChannelsUpdated = { channels, nowMs ->
                handleHardwareStickChannels(channels, nowMs)
            },
            onConnectionChanged = { connected, _, detail ->
                settingsDialogRcStatusObserver?.invoke(connected, detail)
            },
        )
        setupListeners()
        ScreenRecordService.stateListener = recordStateListener
        updateRecordButtonUi()
        if (ScreenRecordService.isRecording) {
            mainHandler.post(recordTimerRunnable)
        }
        applyModelSelection(activeModel, reconnect = true)
    }

    override fun onStart() {
        super.onStart()
        stickController.start()
    }

    override fun onStop() {
        super.onStop()
        hardwareStickActive = false
        lastStickSampleMs = 0L
        stickController.stop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveFullscreen()
    }

    override fun onDestroy() {
        sessionGeneration++
        mainHandler.removeCallbacks(virtualRenderLoop)
        mainHandler.removeCallbacks(hideToastRunnable)
        mainHandler.removeCallbacks(recordTimerRunnable)
        if (ScreenRecordService.stateListener === recordStateListener) {
            ScreenRecordService.stateListener = null
        }
        if (isFinishing && ScreenRecordService.isRecording) {
            startService(Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_STOP
            })
        }
        rtspController.stop()
        transport?.stop()
        super.onDestroy()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun bindViews() {
        rtspSurfaceView = findViewById(R.id.rtspSurfaceView)
        virtualVideoView = findViewById(R.id.virtualVideoView)

        tabD75 = findViewById(R.id.tabD75)
        tabD65 = findViewById(R.id.tabD65)
        tabJielian = findViewById(R.id.tabJielian)
        txtLinkBadge = findViewById(R.id.txtLinkBadge)
        btnSettings = findViewById(R.id.btnSettings)
        btnRecord = findViewById(R.id.btnRecord)
        viewRecordIcon = findViewById(R.id.viewRecordIcon)
        txtRecordLabel = findViewById(R.id.txtRecordLabel)
        txtToastBar = findViewById(R.id.txtToastBar)

        dotDetect = findViewById(R.id.dotDetect)
        txtDetectStatus = findViewById(R.id.txtDetectStatus)
        dotTrack = findViewById(R.id.dotTrack)
        txtTrackStatus = findViewById(R.id.txtTrackStatus)
        dotLock = findViewById(R.id.dotLock)
        txtLockStatus = findViewById(R.id.txtLockStatus)
        btnElockToggle = findViewById(R.id.btnElockToggle)
        btnWide = findViewById(R.id.btnWide)
        btnTele = findViewById(R.id.btnTele)
        btnDetect = findViewById(R.id.btnDetect)
        btnAutoLock = findViewById(R.id.btnAutoLock)
        btnCancelTrack = findViewById(R.id.btnCancelTrack)

        dockBottomCenter = findViewById(R.id.dockBottomCenter)
        editPitch = findViewById(R.id.editPitch)
        editYaw = findViewById(R.id.editYaw)
        btnApplyAngles = findViewById(R.id.btnApplyAngles)
        txtMemHint = findViewById(R.id.txtMemHint)

        txtTelPitch = findViewById(R.id.txtTelPitch)
        txtTelYaw = findViewById(R.id.txtTelYaw)
        xyPadView = findViewById(R.id.xyPadView)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnCursorLock = findViewById(R.id.btnCursorLock)
    }

    private fun setupListeners() {
        tabD65.setOnClickListener { onModelTabClicked(SeekerModel.D65) }
        tabJielian.setOnClickListener { onModelTabClicked(SeekerModel.JIELIAN) }
        tabD75.setOnClickListener { onModelTabClicked(SeekerModel.D75) }

        btnSettings.setOnClickListener { showSettingsDialog() }
        btnRecord.setOnClickListener { onRecordButtonClicked() }

        // 单键框架电锁切换
        btnElockToggle.setOnClickListener {
            val targetLock = !isCurrentlyElectricLocked()
            executePlan(SeekerCommandPlanner.planElectricLock(activeModel, lock = targetLock))
        }

        // 目标检测 & 自动锁定（联动）
        btnDetect.setOnClickListener {
            val tel = latestTelemetry
            executePlan(
                SeekerCommandPlanner.planToggleDetection(
                    model = activeModel,
                    currentlyDetecting = tel?.detectionEnabled == true,
                    currentlyAutoLocking = tel?.autoLockEnabled == true,
                )
            )
        }
        btnAutoLock.setOnClickListener {
            val tel = latestTelemetry
            executePlan(
                SeekerCommandPlanner.planToggleAutoLock(
                    model = activeModel,
                    currentlyAutoLocking = tel?.autoLockEnabled == true,
                    currentlyDetecting = tel?.detectionEnabled == true,
                    electricLocked = isCurrentlyElectricLocked(),
                )
            )
        }
        btnCancelTrack.setOnClickListener {
            transport?.sendRawControl(
                AishengProtocol.ControlFrame(AishengProtocol.CMD_CANCEL_LOCK),
                "TX [0x8E] 解除锁定",
            )
        }

        // 长焦 / 短焦切换（同步写入本地 station_state.ini 记忆）
        btnWide.setOnClickListener { switchLensWithPersistence(AishengProtocol.LensMode.WIDE) }
        btnTele.setOnClickListener { switchLensWithPersistence(AishengProtocol.LensMode.TELE) }

        // 俯仰 / 偏航双轴角度下发
        btnApplyAngles.setOnClickListener { applyBottomAngles() }

        // 右下角长方形无回弹二维摇杆回调
        xyPadView.onBlockedTouch = {
            padBlockedReason()?.let { showToast(it) }
        }
        xyPadView.listener = object : NonSpringXyPadView.OnPadChangeListener {
            override fun onPositionChanged(nx: Float, ny: Float, isFinal: Boolean) {
                val blocked = padBlockedReason()
                if (blocked != null) {
                    if (isFinal) showToast(blocked)
                    return
                }
                val now = System.currentTimeMillis()
                if (activeModel.hasGimbal) {
                    val (targetYaw, targetPitch) = activeModel.normToAngles(nx, ny)
                    targetYawDeg = targetYaw
                    targetPitchDeg = targetPitch
                    targetAnglesSyncedWithTelemetry = true
                    txtTelPitch.text = "%.1f°".format(targetPitch)
                    txtTelYaw.text = "%+.1f°".format(targetYaw)
                    if (isFinal || now - lastPadTxMs >= 85L) {
                        lastPadTxMs = now
                        if (isFinal) {
                            configStore.saveRememberedAngles(activeModel, targetPitch, targetYaw)
                            editPitch.setText("%.1f".format(targetPitch))
                            editYaw.setText("%.1f".format(targetYaw))
                            updateMemoryHint(targetPitch, targetYaw)
                        }
                        val desc = if (isFinal) {
                            "0x90 保持指向：俯 %.1f° / 偏 %+.1f°".format(targetPitch, targetYaw)
                        } else {
                            null
                        }
                        transport?.sendRawControl(
                            AishengProtocol.ControlFrame(
                                command = AishengProtocol.CMD_SPECIFIED_ANGLE,
                                p1 = (targetYaw * 100f).roundToInt(),
                                p2 = (targetPitch * 100f).roundToInt(),
                            ),
                            desc,
                        )
                    }
                } else {
                    if (isFinal) {
                        transport?.sendRawControl(
                            AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, 0, 0),
                            "0xB1 捷联光标停止",
                        )
                    } else if (now - lastPadTxMs >= 70L) {
                        val dx = ((nx - lastJielianNormX) * 260f).roundToInt().coerceIn(-100, 100)
                        val dy = ((ny - lastJielianNormY) * 260f).roundToInt().coerceIn(-100, 100)
                        lastJielianNormX = nx
                        lastJielianNormY = ny
                        lastPadTxMs = now
                        if (dx != 0 || dy != 0) {
                            transport?.sendRawControl(
                                AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, dx, dy),
                                null,
                            )
                        }
                    }
                }
            }

            override fun onRecenterRequested() {
                handlePadRecenter()
            }
        }

        btnRecenter.setOnClickListener {
            val blocked = padBlockedReason()
            if (blocked != null) {
                showToast(blocked)
                return@setOnClickListener
            }
            xyPadView.smoothResetToCenter(notifyListener = true)
        }
        btnCursorLock.setOnClickListener {
            transport?.sendRawControl(
                AishengProtocol.ControlFrame(AishengProtocol.CMD_CURSOR_LOCK),
                "TX [0xE8] 捷联光标目标锁定",
            )
        }
    }

    private fun handlePadRecenter() {
        lastJielianNormX = 0f
        lastJielianNormY = 0f
        hardwareStickActive = false
        if (activeModel.hasGimbal) {
            targetYawDeg = 0f
            targetPitchDeg = 0f
            targetAnglesSyncedWithTelemetry = true
            executePlan(SeekerCommandPlanner.planRecenter(activeModel, isCurrentlyElectricLocked()))
        } else {
            transport?.sendRawControl(
                AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, 0, 0),
                "捷联光标摇杆已回中",
            )
        }
    }

    private fun onModelTabClicked(model: SeekerModel) {
        if (model == activeModel) return
        applyModelSelection(model, reconnect = true)
    }

    private fun applyModelSelection(model: SeekerModel, reconnect: Boolean) {
        activeModel = model
        configStore.activeModel = model
        latestTelemetry = null
        targetYawDeg = 0f
        targetPitchDeg = 0f
        targetAnglesSyncedWithTelemetry = false
        hardwareStickActive = false
        lastStickSampleMs = 0L

        val cfg = configStore.loadModelConfig(model)
        editPitch.setText("%.1f".format(cfg.rememberedPitchDeg))
        editYaw.setText("%.1f".format(cfg.rememberedYawDeg))
        xyPadView.setNormalizedPosition(0f, 0f, animate = true)

        styleModelTab(tabD65, model == SeekerModel.D65)
        styleModelTab(tabJielian, model == SeekerModel.JIELIAN)
        styleModelTab(tabD75, model == SeekerModel.D75)

        val hasGimbal = model.hasGimbal
        val hasDualLens = model.hasDualLens

        btnElockToggle.isEnabled = hasGimbal
        btnElockToggle.alpha = if (hasGimbal) 1f else 0.4f

        btnWide.isEnabled = hasDualLens
        btnTele.isEnabled = hasDualLens
        btnWide.alpha = if (hasDualLens) 1f else 0.36f
        btnTele.alpha = if (hasDualLens) 1f else 0.36f

        editPitch.isEnabled = hasGimbal
        editYaw.isEnabled = hasGimbal
        btnApplyAngles.isEnabled = hasGimbal
        dockBottomCenter.alpha = if (hasGimbal) 1f else 0.42f

        if (hasGimbal) {
            xyPadView.setCardinalLabels("仰", "俯", "左", "右")
            btnRecenter.text = "归中 0°"
            btnCursorLock.visibility = View.GONE
            updateMemoryHint(cfg.rememberedPitchDeg, cfg.rememberedYawDeg)
        } else {
            xyPadView.setCardinalLabels("上", "下", "左", "右")
            btnRecenter.text = "回中"
            btnCursorLock.visibility = View.VISIBLE
            txtMemHint.text = "无云台"
        }

        renderTelemetryUi(null)
        if (reconnect) {
            restartSession()
        }
    }

    private fun createSessionListener(gen: Long): SeekerTransport.Listener =
        object : SeekerTransport.Listener {
            override fun onConnectionChanged(connected: Boolean, summary: String) {
                mainHandler.post {
                    if (gen != sessionGeneration) return@post
                    handleConnectionChanged(connected, summary)
                }
            }

            override fun onTelemetry(frame: AishengProtocol.TelemetryFrame, hz: Int) {
                mainHandler.post {
                    if (gen != sessionGeneration) return@post
                    latestTelemetry = frame
                    telemetryHz = hz
                    if (!startupSyncDoneForSession) {
                        startupSyncDoneForSession = true
                        if (runMode == ConfigStore.RunMode.REAL) {
                            val desiredLens = configStore.loadModelConfig(activeModel).rememberedLens
                            val syncSteps = SeekerCommandPlanner.planStartupSync(activeModel, frame, desiredLens)
                            if (syncSteps.isNotEmpty()) {
                                transport?.sendPlanned(syncSteps)
                            }
                        }
                    }
                    if (!targetAnglesSyncedWithTelemetry && activeModel.hasGimbal && !xyPadView.isDragging && !hardwareStickActive) {
                        targetYawDeg = activeModel.clampYaw(frame.yawDeg)
                        targetPitchDeg = activeModel.clampPitch(frame.pitchDeg)
                        targetAnglesSyncedWithTelemetry = true
                        val (nx, ny) = activeModel.anglesToNorm(targetYawDeg, targetPitchDeg)
                        xyPadView.setNormalizedPosition(nx, ny, animate = false)
                    }
                    renderTelemetryUi(frame)
                }
            }

            override fun onLog(message: String) {
                mainHandler.post {
                    if (gen != sessionGeneration) return@post
                    showToast(message)
                }
            }
        }

    private fun restartSession() {
        val gen = ++sessionGeneration
        lastReportedConnected = null
        startupSyncDoneForSession = false
        linkConnected = false
        telemetryHz = 0
        latestTelemetry = null
        latestVideoStats = null

        mainHandler.removeCallbacks(virtualRenderLoop)
        rtspController.stop()
        transport?.stop()
        renderTelemetryUi(null)

        val sessionListener = createSessionListener(gen)
        val cfg = configStore.loadModelConfig(activeModel)
        if (runMode == ConfigStore.RunMode.VIRTUAL) {
            rtspSurfaceView.visibility = View.GONE
            virtualVideoView.visibility = View.VISIBLE
            transport = VirtualSeekerTransport(activeModel, cfg.rememberedLens, sessionListener).also { it.start() }
            mainHandler.post(virtualRenderLoop)
        } else {
            virtualVideoView.visibility = View.GONE
            rtspSurfaceView.visibility = View.VISIBLE
            transport = TcpSeekerTransport(activeModel, cfg.host, cfg.port, sessionListener).also { it.start() }
            rtspController.start(cfg.rtspUrl, rtspTransport)
            showToast("正在连接 ${activeModel.displayName} (${cfg.host}:${cfg.port})")
        }
    }

    private fun switchLensWithPersistence(targetLens: AishengProtocol.LensMode) {
        val cur = latestTelemetry?.lensMode ?: configStore.loadModelConfig(activeModel).rememberedLens
        val plan = SeekerCommandPlanner.planSwitchLens(activeModel, cur, targetLens)
        if (plan is SeekerCommandPlanner.PlanResult.Commands) {
            configStore.saveRememberedLens(activeModel, targetLens)
        }
        executePlan(plan)
    }

    private fun applyBottomAngles() {
        if (!activeModel.hasGimbal) return
        hideKeyboard()
        if (isRealOffline()) {
            showToast("导引头离线，无法下发角度")
            return
        }
        val pitch = activeModel.clampPitch(editPitch.text.toString().toFloatOrNull() ?: 0f)
        val yaw = activeModel.clampYaw(editYaw.text.toString().toFloatOrNull() ?: 0f)
        editPitch.setText("%.1f".format(pitch))
        editYaw.setText("%.1f".format(yaw))

        val plan = SeekerCommandPlanner.planSetAngles(
            model = activeModel,
            yawDeg = yaw,
            pitchDeg = pitch,
            electricLocked = isCurrentlyElectricLocked(),
        )
        if (plan is SeekerCommandPlanner.PlanResult.Commands) {
            targetYawDeg = yaw
            targetPitchDeg = pitch
            targetAnglesSyncedWithTelemetry = true
            configStore.saveRememberedAngles(activeModel, pitch, yaw)
            updateMemoryHint(pitch, yaw)
            val (nx, ny) = activeModel.anglesToNorm(yaw, pitch)
            xyPadView.setNormalizedPosition(nx, ny, animate = true)
        }
        executePlan(plan)
    }

    private fun executePlan(plan: SeekerCommandPlanner.PlanResult) {
        when (plan) {
            is SeekerCommandPlanner.PlanResult.Blocked -> showToast(plan.reason)
            is SeekerCommandPlanner.PlanResult.Commands -> {
                if (plan.steps.isNotEmpty()) {
                    transport?.sendPlanned(plan.steps)
                }
            }
        }
    }

    private fun isCurrentlyElectricLocked(): Boolean {
        if (!activeModel.hasGimbal) return false
        return latestTelemetry?.isElectricLocked ?: false
    }

    private fun isRealOffline(): Boolean =
        runMode == ConfigStore.RunMode.REAL && !linkConnected

    private fun padBlockedReason(): String? = when {
        isRealOffline() -> "导引头离线，暂不可调角"
        activeModel.hasGimbal && isCurrentlyElectricLocked() ->
            "当前电锁已开，请先点击左下角「电锁 开」关闭电锁"
        else -> null
    }

    private fun updateMemoryHint(pitch: Float, yaw: Float) {
        txtMemHint.text = "%.0f/%.0f".format(pitch, yaw)
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val cfg = configStore.loadModelConfig(activeModel)

        val txtTitle = view.findViewById<TextView>(R.id.txtDlgTitle)
        val rbVirtual = view.findViewById<RadioButton>(R.id.rbVirtual)
        val rbReal = view.findViewById<RadioButton>(R.id.rbReal)
        val editHost = view.findViewById<EditText>(R.id.dlgEditHost)
        val editPort = view.findViewById<EditText>(R.id.dlgEditPort)
        val editRtsp = view.findViewById<EditText>(R.id.dlgEditRtsp)
        val rbRtspAuto = view.findViewById<RadioButton>(R.id.rbRtspAuto)
        val rbRtspUdp = view.findViewById<RadioButton>(R.id.rbRtspUdp)
        val rbRtspTcp = view.findViewById<RadioButton>(R.id.rbRtspTcp)
        val cbStickEnabled = view.findViewById<CheckBox>(R.id.cbStickEnabled)
        val txtStickLinkStatus = view.findViewById<TextView>(R.id.txtStickLinkStatus)
        val editYawCh = view.findViewById<EditText>(R.id.dlgEditYawCh)
        val editPitchCh = view.findViewById<EditText>(R.id.dlgEditPitchCh)
        val cbInvertYaw = view.findViewById<CheckBox>(R.id.cbInvertYaw)
        val cbInvertPitch = view.findViewById<CheckBox>(R.id.cbInvertPitch)
        val editStickSpeed = view.findViewById<EditText>(R.id.dlgEditStickSpeed)
        val txtStickLiveMonitor = view.findViewById<TextView>(R.id.txtStickLiveMonitor)
        val txtBuildVersion = view.findViewById<TextView>(R.id.txtBuildVersion)

        txtTitle.text = "${activeModel.displayName} — 连接与运行模式设置"
        rbVirtual.isChecked = runMode == ConfigStore.RunMode.VIRTUAL
        rbReal.isChecked = runMode == ConfigStore.RunMode.REAL
        editHost.setText(cfg.host)
        editPort.setText(cfg.port.toString())
        editRtsp.setText(cfg.rtspUrl)
        rbRtspAuto.isChecked = rtspTransport == ConfigStore.RtspTransport.AUTO
        rbRtspUdp.isChecked = rtspTransport == ConfigStore.RtspTransport.UDP
        rbRtspTcp.isChecked = rtspTransport == ConfigStore.RtspTransport.TCP
        cbStickEnabled.isChecked = stickConfig.enabled
        editYawCh.setText(stickConfig.yawChannel.toString())
        editPitchCh.setText(stickConfig.pitchChannel.toString())
        cbInvertYaw.isChecked = stickConfig.invertYaw
        cbInvertPitch.isChecked = stickConfig.invertPitch
        editStickSpeed.setText(String.format(Locale.US, "%.0f", stickConfig.maxSpeedDps))
        txtBuildVersion.text = "版本号：${BuildConfig.BUILD_VERSION_TIME}"

        fun renderRcStatus(connected: Boolean, detail: String) {
            txtStickLinkStatus.text = detail
            txtStickLinkStatus.setTextColor(Color.parseColor(if (connected) "#34D399" else "#FBBF24"))
        }
        renderRcStatus(stickController.isRcConnected, stickController.statusDetail)

        var baselineChannels: IntArray? = stickController.lastChannels?.copyOf()
        fun renderLiveChannels(channels: IntArray) {
            if (baselineChannels == null && channels.isNotEmpty()) {
                baselineChannels = channels.copyOf()
            }
            val yawCh = editYawCh.text.toString().toIntOrNull()?.coerceIn(1, 16) ?: stickConfig.yawChannel
            val pitchCh = editPitchCh.text.toString().toIntOrNull()?.coerceIn(1, 16) ?: stickConfig.pitchChannel
            val yawVal = channels.getOrNull(yawCh - 1) ?: 0
            val pitchVal = channels.getOrNull(pitchCh - 1) ?: 0
            val active = HardwareStickMapper.detectActiveChannels(channels, baselineChannels)
            txtStickLiveMonitor.text = if (active.isNotEmpty()) {
                val moved = active.joinToString("  ") { sample ->
                    val sign = if (sample.deltaFromBaseline >= 0) "+" else ""
                    "CH${sample.channel1Based}=${sample.rawValue}(${sign}${sample.deltaFromBaseline})"
                }
                "拨动识别：$moved  |  当前: 偏航CH$yawCh=$yawVal 俯仰CH$pitchCh=$pitchVal"
            } else {
                "拨动左下角 X3/Y3 即可识别通道  |  当前(${channels.size}路): 偏航CH$yawCh=$yawVal 俯仰CH$pitchCh=$pitchVal"
            }
        }
        stickController.lastChannels?.let { renderLiveChannels(it) }

        settingsDialogRcStatusObserver = { connected, detail ->
            renderRcStatus(connected, detail)
        }
        settingsDialogChannelObserver = { channels ->
            renderLiveChannels(channels)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .create()
        dialog.setOnDismissListener {
            settingsDialogChannelObserver = null
            settingsDialogRcStatusObserver = null
        }

        view.findViewById<View>(R.id.dlgBtnCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.dlgBtnSave).setOnClickListener {
            val newMode = if (rbReal.isChecked) ConfigStore.RunMode.REAL else ConfigStore.RunMode.VIRTUAL
            val newTransport = when {
                rbRtspUdp.isChecked -> ConfigStore.RtspTransport.UDP
                rbRtspTcp.isChecked -> ConfigStore.RtspTransport.TCP
                else -> ConfigStore.RtspTransport.AUTO
            }
            val host = editHost.text.toString().trim()
            val port = editPort.text.toString().trim().toIntOrNull() ?: 8001
            val rtsp = editRtsp.text.toString().trim()
            val newStickCfg = stickConfig.copy(
                enabled = cbStickEnabled.isChecked,
                yawChannel = editYawCh.text.toString().trim().toIntOrNull() ?: stickConfig.yawChannel,
                pitchChannel = editPitchCh.text.toString().trim().toIntOrNull() ?: stickConfig.pitchChannel,
                invertYaw = cbInvertYaw.isChecked,
                invertPitch = cbInvertPitch.isChecked,
                maxSpeedDps = editStickSpeed.text.toString().trim().toFloatOrNull() ?: stickConfig.maxSpeedDps,
            ).sanitized()

            val needReconnectSession = (newMode != runMode) ||
                (newTransport != rtspTransport) ||
                (host.ifEmpty { cfg.host } != cfg.host) ||
                (port.coerceIn(1, 65535) != cfg.port) ||
                (rtsp.ifEmpty { cfg.rtspUrl } != cfg.rtspUrl)

            runMode = newMode
            rtspTransport = newTransport
            stickConfig = newStickCfg
            configStore.runMode = newMode
            configStore.rtspTransport = newTransport
            configStore.stickConfig = newStickCfg
            configStore.saveConnection(activeModel, host, port, rtsp)
            dialog.dismiss()
            if (needReconnectSession) {
                restartSession()
            } else {
                showToast("物理小摇杆配置已保存：偏航 CH${newStickCfg.yawChannel} / 俯仰 CH${newStickCfg.pitchChannel}")
            }
        }
        dialog.show()
    }

    private fun handleHardwareStickChannels(channels: IntArray, nowMs: Long) {
        // 设置弹窗打开时仅刷新实时通道监测，不误触云台转动
        val observer = settingsDialogChannelObserver
        if (observer != null) {
            observer.invoke(channels)
            lastStickSampleMs = nowMs
            return
        }

        val dtSec = if (lastStickSampleMs > 0L) {
            ((nowMs - lastStickSampleMs) / 1000f).coerceIn(0f, HardwareStickMapper.MAX_STEP_DT_SEC)
        } else {
            0.1f
        }
        lastStickSampleMs = nowMs

        if (!stickConfig.enabled || xyPadView.isDragging) {
            hardwareStickActive = false
            return
        }

        val blocked = padBlockedReason()
        if (blocked != null) {
            hardwareStickActive = false
            val (rawNx, rawNy) = HardwareStickMapper.readNormalizedAxes(channels, stickConfig)
            if ((rawNx != 0f || rawNy != 0f) && nowMs - lastStickLockToastMs >= 2000L) {
                lastStickLockToastMs = nowMs
                showToast(blocked)
            }
            return
        }

        if (activeModel.hasGimbal) {
            val step = HardwareStickMapper.stepGimbal(
                currentYawDeg = targetYawDeg,
                currentPitchDeg = targetPitchDeg,
                rawChannels = channels,
                dtSec = dtSec,
                model = activeModel,
                config = stickConfig,
                wasActive = hardwareStickActive,
            )
            hardwareStickActive = step.active

            if (step.active) {
                targetYawDeg = step.yawDeg
                targetPitchDeg = step.pitchDeg
                targetAnglesSyncedWithTelemetry = true
                val (nx, ny) = activeModel.anglesToNorm(targetYawDeg, targetPitchDeg)
                xyPadView.setNormalizedPosition(nx, ny, animate = false)
                txtTelPitch.text = "%.1f°".format(targetPitchDeg)
                txtTelYaw.text = "%+.1f°".format(targetYawDeg)
                if (nowMs - lastStickTxMs >= 85L) {
                    lastStickTxMs = nowMs
                    transport?.sendRawControl(
                        AishengProtocol.ControlFrame(
                            command = AishengProtocol.CMD_SPECIFIED_ANGLE,
                            p1 = (targetYawDeg * 100f).roundToInt(),
                            p2 = (targetPitchDeg * 100f).roundToInt(),
                        ),
                        null,
                    )
                }
            } else if (step.justReleased) {
                lastStickTxMs = nowMs
                configStore.saveRememberedAngles(activeModel, targetPitchDeg, targetYawDeg)
                if (!editPitch.hasFocus() && !editYaw.hasFocus()) {
                    editPitch.setText("%.1f".format(targetPitchDeg))
                    editYaw.setText("%.1f".format(targetYawDeg))
                }
                updateMemoryHint(targetPitchDeg, targetYawDeg)
                transport?.sendRawControl(
                    AishengProtocol.ControlFrame(
                        command = AishengProtocol.CMD_SPECIFIED_ANGLE,
                        p1 = (targetYawDeg * 100f).roundToInt(),
                        p2 = (targetPitchDeg * 100f).roundToInt(),
                    ),
                    "硬件摇杆保持：俯 %.1f° / 偏 %+.1f°".format(targetPitchDeg, targetYawDeg),
                )
            }
        } else {
            val step = HardwareStickMapper.stepJielianCursor(
                rawChannels = channels,
                config = stickConfig,
                wasActive = hardwareStickActive,
            )
            hardwareStickActive = step.active
            if (step.active) {
                xyPadView.setNormalizedPosition(step.normX, step.normY, animate = false)
                if (nowMs - lastStickTxMs >= 70L && (step.dx != 0 || step.dy != 0)) {
                    lastStickTxMs = nowMs
                    transport?.sendRawControl(
                        AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, step.dx, step.dy),
                        null,
                    )
                }
            } else if (step.justReleased) {
                lastStickTxMs = nowMs
                xyPadView.smoothResetToCenter(notifyListener = false)
                transport?.sendRawControl(
                    AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, 0, 0),
                    "硬件摇杆：捷联光标停止",
                )
            }
        }
    }

    // --- 当前会话状态回调（已通过 sessionGeneration 在主线程串行校验） ---

    private fun handleConnectionChanged(connected: Boolean, summary: String) {
        linkConnected = connected
        updateLinkBadge()
        if (!connected) {
            hardwareStickActive = false
            targetAnglesSyncedWithTelemetry = false
            renderTelemetryUi(null)
        }
        // 仅在连接态发生变化时弹一次提示，避免持续离线重试时周期性重复弹窗
        if (lastReportedConnected != connected) {
            lastReportedConnected = connected
            showToast(summary)
        }
    }

    private fun updateLinkBadge() {
        val prefix = if (runMode == ConfigStore.RunMode.VIRTUAL) "仿真" else "TCP"
        val stats = if (runMode == ConfigStore.RunMode.REAL) latestVideoStats else null
        val ctrlText = if (linkConnected) "$prefix ${telemetryHz}Hz" else "离线"
        txtLinkBadge.text = if (stats != null) {
            "$ctrlText · ${stats.codec}/${stats.transport} ${stats.fps}fps ${stats.pipelineMs}ms"
        } else {
            ctrlText
        }
        val healthy = linkConnected || stats != null
        txtLinkBadge.setTextColor(Color.parseColor(if (healthy) "#34D399" else "#F87171"))
    }

    private fun renderTelemetryUi(frame: AishengProtocol.TelemetryFrame?) {
        updateLinkBadge()

        // 1. 左下角按钮上方：检测状态胶囊 + 检测按钮
        val detecting = frame?.detectionEnabled == true
        val targetCount = frame?.detectedTargetCount ?: 0
        if (!linkConnected || frame == null) {
            setDotColor(dotDetect, "#64748B")
            txtDetectStatus.text = "检测 离线"
            txtDetectStatus.setTextColor(Color.parseColor("#94A3B8"))
        } else if (detecting) {
            setDotColor(dotDetect, "#38BDF8")
            txtDetectStatus.text = "检测 识别($targetCount)"
            txtDetectStatus.setTextColor(Color.parseColor("#38BDF8"))
        } else {
            setDotColor(dotDetect, "#64748B")
            txtDetectStatus.text = "检测 关"
            txtDetectStatus.setTextColor(Color.parseColor("#CBD5E1"))
        }

        btnDetect.text = if (detecting) "检测 开" else "检测 关"
        btnDetect.setBackgroundResource(if (detecting) R.drawable.bg_hud_btn_active else R.drawable.bg_hud_btn)
        btnDetect.setTextColor(Color.parseColor(if (detecting) "#0F172A" else "#CBD5E1"))

        // 2. 左下角按钮上方：跟踪状态胶囊 + 自锁按钮
        val tracking = frame?.trackingValid == true
        val autoLock = frame?.autoLockEnabled == true
        when {
            !linkConnected || frame == null -> {
                setDotColor(dotTrack, "#64748B")
                txtTrackStatus.text = "离线"
                txtTrackStatus.setTextColor(Color.parseColor("#94A3B8"))
            }
            tracking -> {
                setDotColor(dotTrack, "#34D399")
                txtTrackStatus.text = "跟踪 已锁定"
                txtTrackStatus.setTextColor(Color.parseColor("#34D399"))
            }
            autoLock -> {
                setDotColor(dotTrack, "#FBBF24")
                txtTrackStatus.text = "跟踪 待锁"
                txtTrackStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            else -> {
                setDotColor(dotTrack, "#64748B")
                txtTrackStatus.text = "未跟踪"
                txtTrackStatus.setTextColor(Color.parseColor("#CBD5E1"))
            }
        }

        btnAutoLock.text = if (autoLock) "自动锁定 开" else "自动锁定 关"
        btnAutoLock.setBackgroundResource(if (autoLock) R.drawable.bg_hud_btn_green else R.drawable.bg_hud_btn)
        btnAutoLock.setTextColor(Color.parseColor(if (autoLock) "#0F172A" else "#CBD5E1"))

        // 3. 左下角按钮上方：电锁状态胶囊 + 单键电锁开/关切换按钮
        xyPadView.padEnabled = (padBlockedReason() == null)
        if (!activeModel.hasGimbal) {
            setDotColor(dotLock, "#94A3B8")
            txtLockStatus.text = "捷联固定"
            txtLockStatus.setTextColor(Color.parseColor("#CBD5E1"))
            btnElockToggle.text = "无框架"
            btnElockToggle.setBackgroundResource(R.drawable.bg_hud_btn)
            btnElockToggle.setTextColor(Color.parseColor("#94A3B8"))
        } else {
            val locked = frame?.isElectricLocked ?: false
            val servoLabel = frame?.servoState?.label ?: "自稳"
            if (locked) {
                setDotColor(dotLock, "#FBBF24")
                txtLockStatus.text = "电锁 开"
                txtLockStatus.setTextColor(Color.parseColor("#FBBF24"))
                btnElockToggle.text = "🔒 电锁 开"
                btnElockToggle.setBackgroundResource(R.drawable.bg_hud_btn_amber)
                btnElockToggle.setTextColor(Color.parseColor("#0F172A"))
            } else {
                setDotColor(dotLock, "#34D399")
                txtLockStatus.text = "电锁关·$servoLabel"
                txtLockStatus.setTextColor(Color.parseColor("#34D399"))
                btnElockToggle.text = "🔓 电锁 关"
                btnElockToggle.setBackgroundResource(R.drawable.bg_hud_btn_green)
                btnElockToggle.setTextColor(Color.parseColor("#0F172A"))
            }
        }

        // 4. 长短焦分段开关（无遥测时回显本地记忆镜头）
        if (activeModel.hasDualLens) {
            val lens = frame?.lensMode?.takeIf { it != AishengProtocol.LensMode.UNKNOWN }
                ?: configStore.loadModelConfig(activeModel).rememberedLens
            val isTele = lens == AishengProtocol.LensMode.TELE
            if (!isTele) {
                btnWide.setBackgroundResource(R.drawable.bg_hud_btn_active)
                btnWide.setTextColor(Color.parseColor("#0F172A"))
                btnTele.background = null
                btnTele.setTextColor(Color.parseColor("#CBD5E1"))
            } else {
                btnTele.setBackgroundResource(R.drawable.bg_hud_btn_active)
                btnTele.setTextColor(Color.parseColor("#0F172A"))
                btnWide.background = null
                btnWide.setTextColor(Color.parseColor("#CBD5E1"))
            }
        } else {
            btnWide.background = null
            btnTele.background = null
            btnWide.setTextColor(Color.parseColor("#64748B"))
            btnTele.setTextColor(Color.parseColor("#64748B"))
        }

        // 5. 右下角摇杆上方：实时俯仰/偏航角度胶囊
        if (!activeModel.hasGimbal) {
            txtTelPitch.text = "固定"
            txtTelYaw.text = "固定"
        } else if (!linkConnected || frame == null) {
            txtTelPitch.text = "--"
            txtTelYaw.text = "--"
        } else if (!hardwareStickActive && !xyPadView.isDragging) {
            txtTelPitch.text = "%.1f°".format(frame.pitchDeg)
            txtTelYaw.text = "%+.1f°".format(frame.yawDeg)
        }
    }

    private fun styleModelTab(view: TextView, selected: Boolean) {
        if (selected) {
            view.setBackgroundResource(R.drawable.bg_hud_btn_active)
            view.setTextColor(Color.parseColor("#0F172A"))
        } else {
            view.background = null
            view.setTextColor(Color.parseColor("#CBD5E1"))
        }
    }

    private fun setDotColor(dot: View, hex: String) {
        val bg = dot.background.mutate() as? GradientDrawable ?: return
        bg.setColor(Color.parseColor(hex))
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.let { view ->
            imm.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
        enableImmersiveFullscreen()
    }

    private fun onRecordButtonClicked() {
        if (ScreenRecordService.isRecording) {
            startService(Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_STOP
            })
        } else {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
        }
    }

    private fun updateRecordButtonUi() {
        if (ScreenRecordService.isRecording) {
            btnRecord.setBackgroundResource(R.drawable.bg_hud_btn_record_active)
            viewRecordIcon.setBackgroundResource(R.drawable.ic_record_stop)
            viewRecordIcon.backgroundTintList = null
            val elapsedSec = ((SystemClock.elapsedRealtime() - ScreenRecordService.recordingStartElapsedMs) / 1000L)
                .coerceAtLeast(0L)
            txtRecordLabel.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            txtRecordLabel.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60L, elapsedSec % 60L)
            txtRecordLabel.setTextColor(Color.WHITE)
        } else {
            btnRecord.setBackgroundResource(R.drawable.bg_hud_btn_record_idle)
            viewRecordIcon.setBackgroundResource(R.drawable.dot_indicator)
            viewRecordIcon.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
            txtRecordLabel.typeface = Typeface.DEFAULT_BOLD
            txtRecordLabel.text = "录制"
            txtRecordLabel.setTextColor(Color.parseColor("#F8FAFC"))
        }
    }

    private fun showToast(msg: String) {
        if (msg.isBlank()) return
        mainHandler.removeCallbacks(hideToastRunnable)
        txtToastBar.animate().cancel()
        txtToastBar.text = msg
        txtToastBar.alpha = 1f
        txtToastBar.visibility = View.VISIBLE
        mainHandler.postDelayed(hideToastRunnable, 2400L)
    }
}
