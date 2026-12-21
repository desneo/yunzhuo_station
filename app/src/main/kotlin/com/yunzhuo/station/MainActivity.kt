package com.yunzhuo.station

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.ui.PlayerView
import com.yunzhuo.station.protocol.AishengProtocol
import com.yunzhuo.station.protocol.SeekerCommandPlanner
import com.yunzhuo.station.protocol.SeekerModel
import kotlin.math.roundToInt

/**
 * 云卓 G16 横屏导引头控制主界面：
 * - 支持艾晟 D75 / 艾晟 D65 / 捷联 A2416A 三款导引头
 * - 全屏 RTSP 视频铺底（无真机时自动切换内置 45B/104B 虚拟协议仿真与实时模拟航拍画面）
 * - 显式展示目标检测、目标跟踪与框架电锁三大状态
 * - 左侧提供框架电锁、目标检测、自动锁定（联动）与长短焦切换
 * - 底部支持同时设定俯仰角与偏航角并按型号持久化记忆
 * - 右侧为无回弹圆形二维摇杆（绝对目标角度映射，松手保持，双击或按钮平滑归中）
 */
class MainActivity : AppCompatActivity(), SeekerTransport.Listener {

    private lateinit var configStore: ConfigStore
    private lateinit var rtspPlayerView: PlayerView
    private lateinit var virtualVideoView: VirtualVideoView
    private lateinit var rtspController: RtspPlayerController

    // 顶部栏
    private lateinit var tabD75: TextView
    private lateinit var tabD65: TextView
    private lateinit var tabJielian: TextView
    private lateinit var dotDetect: View
    private lateinit var txtDetectStatus: TextView
    private lateinit var dotTrack: View
    private lateinit var txtTrackStatus: TextView
    private lateinit var dotLock: View
    private lateinit var txtLockStatus: TextView
    private lateinit var txtLinkBadge: TextView
    private lateinit var btnHudClean: TextView
    private lateinit var btnSettings: TextView

    // 左侧操控区
    private lateinit var hudLeft: View
    private lateinit var txtElockTag: TextView
    private lateinit var btnUnlock: TextView
    private lateinit var btnElock: TextView
    private lateinit var btnDetect: TextView
    private lateinit var btnAutoLock: TextView
    private lateinit var btnCancelTrack: TextView
    private lateinit var txtLensTag: TextView
    private lateinit var btnWide: TextView
    private lateinit var btnTele: TextView

    // 右侧摇杆区
    private lateinit var hudRight: View
    private lateinit var txtTelPitch: TextView
    private lateinit var txtTelYaw: TextView
    private lateinit var txtPadTitle: TextView
    private lateinit var txtPadNorm: TextView
    private lateinit var xyPadView: NonSpringXyPadView
    private lateinit var btnRecenter: TextView
    private lateinit var btnCursorLock: TextView

    // 底部双轴设定区与日志条
    private lateinit var hudBottom: View
    private lateinit var txtAngleMem: TextView
    private lateinit var txtAngleLimits: TextView
    private lateinit var editPitch: EditText
    private lateinit var editYaw: EditText
    private lateinit var btnApplyAngles: TextView
    private lateinit var angleStepButtons: List<View>
    private lateinit var txtLogBar: TextView
    private lateinit var txtVideoStatus: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var transport: SeekerTransport? = null
    private var activeModel: SeekerModel = SeekerModel.D75
    private var runMode: ConfigStore.RunMode = ConfigStore.RunMode.VIRTUAL
    private var hudClean = false

    @Volatile
    private var latestTelemetry: AishengProtocol.TelemetryFrame? = null
    @Volatile
    private var linkConnected: Boolean = false
    @Volatile
    private var telemetryHz: Int = 0

    // 摇杆拖拽节流控制（避免 0x90 / 0xB1 高频拥塞）
    private var lastPadTxMs: Long = 0L
    private var lastJielianNormX: Float = 0f
    private var lastJielianNormY: Float = 0f

    // 30fps 虚拟视频画布刷新定时任务
    private val virtualRenderLoop = object : Runnable {
        override fun run() {
            if (runMode == ConfigStore.RunMode.VIRTUAL) {
                virtualVideoView.updateSnapshot(transport?.virtualSceneSnapshot())
                mainHandler.postDelayed(this, 33L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        configStore = ConfigStore(this)
        activeModel = configStore.activeModel
        runMode = configStore.runMode

        bindViews()
        rtspController = RtspPlayerController(this, rtspPlayerView) { status ->
            mainHandler.post { txtVideoStatus.text = status }
        }
        setupListeners()
        applyModelSelection(activeModel, reconnect = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveFullscreen()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(virtualRenderLoop)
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
        rtspPlayerView = findViewById(R.id.rtspPlayerView)
        virtualVideoView = findViewById(R.id.virtualVideoView)

        tabD75 = findViewById(R.id.tabD75)
        tabD65 = findViewById(R.id.tabD65)
        tabJielian = findViewById(R.id.tabJielian)
        dotDetect = findViewById(R.id.dotDetect)
        txtDetectStatus = findViewById(R.id.txtDetectStatus)
        dotTrack = findViewById(R.id.dotTrack)
        txtTrackStatus = findViewById(R.id.txtTrackStatus)
        dotLock = findViewById(R.id.dotLock)
        txtLockStatus = findViewById(R.id.txtLockStatus)
        txtLinkBadge = findViewById(R.id.txtLinkBadge)
        btnHudClean = findViewById(R.id.btnHudClean)
        btnSettings = findViewById(R.id.btnSettings)

        hudLeft = findViewById(R.id.hudLeft)
        txtElockTag = findViewById(R.id.txtElockTag)
        btnUnlock = findViewById(R.id.btnUnlock)
        btnElock = findViewById(R.id.btnElock)
        btnDetect = findViewById(R.id.btnDetect)
        btnAutoLock = findViewById(R.id.btnAutoLock)
        btnCancelTrack = findViewById(R.id.btnCancelTrack)
        txtLensTag = findViewById(R.id.txtLensTag)
        btnWide = findViewById(R.id.btnWide)
        btnTele = findViewById(R.id.btnTele)

        hudRight = findViewById(R.id.hudRight)
        txtTelPitch = findViewById(R.id.txtTelPitch)
        txtTelYaw = findViewById(R.id.txtTelYaw)
        txtPadTitle = findViewById(R.id.txtPadTitle)
        txtPadNorm = findViewById(R.id.txtPadNorm)
        xyPadView = findViewById(R.id.xyPadView)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnCursorLock = findViewById(R.id.btnCursorLock)

        hudBottom = findViewById(R.id.hudBottom)
        txtAngleMem = findViewById(R.id.txtAngleMem)
        txtAngleLimits = findViewById(R.id.txtAngleLimits)
        editPitch = findViewById(R.id.editPitch)
        editYaw = findViewById(R.id.editYaw)
        btnApplyAngles = findViewById(R.id.btnApplyAngles)
        angleStepButtons = listOf(
            findViewById(R.id.btnPitchM5),
            findViewById(R.id.btnPitchM1),
            findViewById(R.id.btnPitchP1),
            findViewById(R.id.btnPitchP5),
            findViewById(R.id.btnYawM5),
            findViewById(R.id.btnYawM1),
            findViewById(R.id.btnYawP1),
            findViewById(R.id.btnYawP5),
        )
        txtLogBar = findViewById(R.id.txtLogBar)
        txtVideoStatus = findViewById(R.id.txtVideoStatus)
    }

    private fun setupListeners() {
        tabD75.setOnClickListener { applyModelSelection(SeekerModel.D75, reconnect = true) }
        tabD65.setOnClickListener { applyModelSelection(SeekerModel.D65, reconnect = true) }
        tabJielian.setOnClickListener { applyModelSelection(SeekerModel.JIELIAN, reconnect = true) }

        btnHudClean.setOnClickListener {
            hudClean = !hudClean
            val vis = if (hudClean) View.GONE else View.VISIBLE
            hudLeft.visibility = vis
            hudRight.visibility = vis
            hudBottom.visibility = vis
            btnHudClean.text = if (hudClean) "展开" else "纯净"
        }

        btnSettings.setOnClickListener { showSettingsDialog() }

        // 电锁开关
        btnUnlock.setOnClickListener {
            executePlan(SeekerCommandPlanner.planElectricLock(activeModel, lock = false))
        }
        btnElock.setOnClickListener {
            executePlan(SeekerCommandPlanner.planElectricLock(activeModel, lock = true))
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
                "TX [0x8E] 取消当前目标锁定",
            )
        }

        // 长焦 / 短焦切换
        btnWide.setOnClickListener {
            val cur = latestTelemetry?.lensMode ?: AishengProtocol.LensMode.UNKNOWN
            executePlan(SeekerCommandPlanner.planSwitchLens(activeModel, cur, AishengProtocol.LensMode.WIDE))
        }
        btnTele.setOnClickListener {
            val cur = latestTelemetry?.lensMode ?: AishengProtocol.LensMode.UNKNOWN
            executePlan(SeekerCommandPlanner.planSwitchLens(activeModel, cur, AishengProtocol.LensMode.TELE))
        }

        // 俯仰/偏航步进与统一下发
        findViewById<View>(R.id.btnPitchM5).setOnClickListener { nudgeAngle(isPitch = true, delta = -5f) }
        findViewById<View>(R.id.btnPitchM1).setOnClickListener { nudgeAngle(isPitch = true, delta = -1f) }
        findViewById<View>(R.id.btnPitchP1).setOnClickListener { nudgeAngle(isPitch = true, delta = 1f) }
        findViewById<View>(R.id.btnPitchP5).setOnClickListener { nudgeAngle(isPitch = true, delta = 5f) }

        findViewById<View>(R.id.btnYawM5).setOnClickListener { nudgeAngle(isPitch = false, delta = -5f) }
        findViewById<View>(R.id.btnYawM1).setOnClickListener { nudgeAngle(isPitch = false, delta = -1f) }
        findViewById<View>(R.id.btnYawP1).setOnClickListener { nudgeAngle(isPitch = false, delta = 1f) }
        findViewById<View>(R.id.btnYawP5).setOnClickListener { nudgeAngle(isPitch = false, delta = 5f) }

        btnApplyAngles.setOnClickListener { applyBottomAngles() }

        // 无回弹圆形二维摇杆回调
        xyPadView.onBlockedTouch = {
            appendLog("当前处于电锁态，请先点击左侧「解除电锁 (0x9E)」")
        }
        xyPadView.listener = object : NonSpringXyPadView.OnPadChangeListener {
            override fun onPositionChanged(nx: Float, ny: Float, isFinal: Boolean) {
                txtPadNorm.text = "%.2f, %.2f".format(nx, ny)
                val now = System.currentTimeMillis()
                if (activeModel.hasGimbal) {
                    if (isCurrentlyElectricLocked()) {
                        if (isFinal) appendLog("当前处于电锁态，请先点击「解除电锁 (0x9E)」")
                        return
                    }
                    val (targetYaw, targetPitch) = activeModel.normToAngles(nx, ny)
                    txtTelPitch.text = "%.1f°".format(targetPitch)
                    txtTelYaw.text = "%+.1f°".format(targetYaw)
                    if (isFinal || now - lastPadTxMs >= 85L) {
                        lastPadTxMs = now
                        val desc = if (isFinal) {
                            "TX [0x90] 松手保持指向：俯仰=%.1f° 偏航=%+.1f°".format(targetPitch, targetYaw)
                        } else {
                            "TX [0x90] 摇杆指向：俯仰=%.1f° 偏航=%+.1f°".format(targetPitch, targetYaw)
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
                    // 捷联 A2416A：拖拽时按增量方向发送 0xB1 移动光标，松手立即发送 0xB1(0,0) 停在当前位置
                    if (isFinal) {
                        transport?.sendRawControl(
                            AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, 0, 0),
                            "TX [0xB1(0,0)] 捷联光标停止",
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
                                "TX [0xB1] 捷联光标移动 ($dx, $dy)",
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
        txtPadNorm.text = "0.00, 0.00"
        lastJielianNormX = 0f
        lastJielianNormY = 0f
        if (activeModel.hasGimbal) {
            executePlan(SeekerCommandPlanner.planRecenter(activeModel, isCurrentlyElectricLocked()))
        } else {
            transport?.sendRawControl(
                AishengProtocol.ControlFrame(AishengProtocol.CMD_FRAME_MOVE, 0, 0),
                "捷联摇杆已平滑回心",
            )
        }
    }

    private fun applyModelSelection(model: SeekerModel, reconnect: Boolean) {
        activeModel = model
        configStore.activeModel = model
        latestTelemetry = null

        val cfg = configStore.loadModelConfig(model)
        editPitch.setText("%.1f".format(cfg.rememberedPitchDeg))
        editYaw.setText("%.1f".format(cfg.rememberedYawDeg))
        xyPadView.setNormalizedPosition(0f, 0f, animate = true)
        txtPadNorm.text = "0.00, 0.00"

        // 更新型号标签高亮
        styleModelTab(tabD75, model == SeekerModel.D75)
        styleModelTab(tabD65, model == SeekerModel.D65)
        styleModelTab(tabJielian, model == SeekerModel.JIELIAN)

        // 按型号能力自适应 UI
        val hasGimbal = model.hasGimbal
        val hasDualLens = model.hasDualLens

        btnUnlock.isEnabled = hasGimbal
        btnElock.isEnabled = hasGimbal
        btnUnlock.alpha = if (hasGimbal) 1f else 0.4f
        btnElock.alpha = if (hasGimbal) 1f else 0.4f

        btnWide.isEnabled = hasDualLens
        btnTele.isEnabled = hasDualLens
        btnWide.alpha = if (hasDualLens) 1f else 0.4f
        btnTele.alpha = if (hasDualLens) 1f else 0.4f

        editPitch.isEnabled = hasGimbal
        editYaw.isEnabled = hasGimbal
        btnApplyAngles.isEnabled = hasGimbal
        btnApplyAngles.alpha = if (hasGimbal) 1f else 0.4f
        angleStepButtons.forEach {
            it.isEnabled = hasGimbal
            it.alpha = if (hasGimbal) 1f else 0.4f
        }

        if (hasGimbal) {
            txtPadTitle.text = "无回弹摇杆"
            xyPadView.setCardinalLabels("仰", "俯", "左", "右")
            btnRecenter.text = "归中 0°（双击）"
            btnCursorLock.visibility = View.GONE
            txtAngleLimits.text = "俯%.0f~+%.0f 偏±%.0f".format(model.pitchMinDeg, model.pitchMaxDeg, model.yawMaxDeg)
            updateMemoryLabel(cfg.rememberedPitchDeg, cfg.rememberedYawDeg)
        } else {
            txtPadTitle.text = "光标摇杆"
            xyPadView.setCardinalLabels("上", "下", "左", "右")
            btnRecenter.text = "圆盘回中"
            btnCursorLock.visibility = View.VISIBLE
            txtAngleMem.text = "捷联 A2416A 无云台，不支持俯仰/偏航设定"
            txtAngleLimits.text = "固定安装"
            txtLensTag.text = "单定焦"
        }

        renderTelemetryUi(null)
        if (reconnect) {
            restartSession()
        }
    }

    private fun restartSession() {
        mainHandler.removeCallbacks(virtualRenderLoop)
        rtspController.stop()
        transport?.stop()

        val cfg = configStore.loadModelConfig(activeModel)
        if (runMode == ConfigStore.RunMode.VIRTUAL) {
            rtspPlayerView.visibility = View.GONE
            virtualVideoView.visibility = View.VISIBLE
            txtVideoStatus.text = "SIM 30fps"
            transport = VirtualSeekerTransport(activeModel, this).also { it.start() }
            mainHandler.post(virtualRenderLoop)
            appendLog("已启动【虚拟协议仿真】${activeModel.displayName}（45B/104B 50Hz 闭环）")
        } else {
            virtualVideoView.visibility = View.GONE
            rtspPlayerView.visibility = View.VISIBLE
            transport = TcpSeekerTransport(activeModel, cfg.host, cfg.port, this).also { it.start() }
            rtspController.start(cfg.rtspUrl)
            appendLog("已启动【真实模式】${activeModel.displayName} TCP ${cfg.host}:${cfg.port} · RTSP ${cfg.rtspUrl}")
        }
    }

    private fun nudgeAngle(isPitch: Boolean, delta: Float) {
        if (!activeModel.hasGimbal) return
        val field = if (isPitch) editPitch else editYaw
        val current = field.text.toString().toFloatOrNull() ?: 0f
        val next = if (isPitch) activeModel.clampPitch(current + delta) else activeModel.clampYaw(current + delta)
        field.setText("%.1f".format(next))
    }

    private fun applyBottomAngles() {
        if (!activeModel.hasGimbal) return
        hideKeyboard()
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
            configStore.saveRememberedAngles(activeModel, pitch, yaw)
            updateMemoryLabel(pitch, yaw)
            val (nx, ny) = activeModel.anglesToNorm(yaw, pitch)
            xyPadView.setNormalizedPosition(nx, ny, animate = true)
            txtPadNorm.text = "%.2f, %.2f".format(nx, ny)
        }
        executePlan(plan)
    }

    private fun executePlan(plan: SeekerCommandPlanner.PlanResult) {
        when (plan) {
            is SeekerCommandPlanner.PlanResult.Blocked -> appendLog("拦截：${plan.reason}")
            is SeekerCommandPlanner.PlanResult.Commands -> {
                if (plan.steps.isNotEmpty()) {
                    transport?.sendPlanned(plan.steps)
                }
            }
        }
    }

    private fun isCurrentlyElectricLocked(): Boolean {
        if (!activeModel.hasGimbal) return false
        return latestTelemetry?.isElectricLocked ?: true
    }

    private fun updateMemoryLabel(pitch: Float, yaw: Float) {
        txtAngleMem.text = "记忆：俯仰 %.1f° · 偏航 %+.1f°".format(pitch, yaw)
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

        txtTitle.text = "${activeModel.displayName} — 连接与运行模式设置"
        rbVirtual.isChecked = runMode == ConfigStore.RunMode.VIRTUAL
        rbReal.isChecked = runMode == ConfigStore.RunMode.REAL
        editHost.setText(cfg.host)
        editPort.setText(cfg.port.toString())
        editRtsp.setText(cfg.rtspUrl)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .create()

        view.findViewById<View>(R.id.dlgBtnCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.dlgBtnSave).setOnClickListener {
            val newMode = if (rbReal.isChecked) ConfigStore.RunMode.REAL else ConfigStore.RunMode.VIRTUAL
            val host = editHost.text.toString().trim()
            val port = editPort.text.toString().trim().toIntOrNull() ?: 8001
            val rtsp = editRtsp.text.toString().trim()

            runMode = newMode
            configStore.runMode = newMode
            configStore.saveConnection(activeModel, host, port, rtsp)
            dialog.dismiss()
            restartSession()
        }
        dialog.show()
    }

    // --- SeekerTransport.Listener 回调（工作线程 -> 主线程刷新） ---

    override fun onConnectionChanged(connected: Boolean, summary: String) {
        linkConnected = connected
        mainHandler.post {
            txtLinkBadge.text = if (connected) {
                val prefix = if (runMode == ConfigStore.RunMode.VIRTUAL) "仿真" else "TCP"
                "$prefix ${telemetryHz}Hz"
            } else {
                "离线"
            }
            txtLinkBadge.setTextColor(if (connected) Color.parseColor("#34D399") else Color.parseColor("#F87171"))
            appendLog(summary)
        }
    }

    override fun onTelemetry(frame: AishengProtocol.TelemetryFrame, hz: Int) {
        latestTelemetry = frame
        telemetryHz = hz
        mainHandler.post { renderTelemetryUi(frame) }
    }

    override fun onLog(message: String) {
        mainHandler.post { appendLog(message) }
    }

    private fun renderTelemetryUi(frame: AishengProtocol.TelemetryFrame?) {
        val prefix = if (runMode == ConfigStore.RunMode.VIRTUAL) "仿真" else "TCP"
        txtLinkBadge.text = if (linkConnected) "$prefix ${telemetryHz}Hz" else "离线"

        // 1. 显式检测状态
        val detecting = frame?.detectionEnabled == true
        val targetCount = frame?.detectedTargetCount ?: 0
        if (!linkConnected || frame == null) {
            setDotColor(dotDetect, "#64748B")
            txtDetectStatus.text = "等待遥测"
            txtDetectStatus.setTextColor(Color.parseColor("#94A3B8"))
        } else if (detecting) {
            setDotColor(dotDetect, "#38BDF8")
            txtDetectStatus.text = "识别中(${targetCount})"
            txtDetectStatus.setTextColor(Color.parseColor("#38BDF8"))
        } else {
            setDotColor(dotDetect, "#64748B")
            txtDetectStatus.text = "关闭"
            txtDetectStatus.setTextColor(Color.parseColor("#CBD5E1"))
        }

        // 左侧检测按钮态
        btnDetect.text = if (detecting) "已开启" else "已关闭"
        btnDetect.setBackgroundResource(if (detecting) R.drawable.bg_hud_btn_active else R.drawable.bg_hud_btn)
        btnDetect.setTextColor(Color.parseColor(if (detecting) "#0F172A" else "#CBD5E1"))

        // 2. 显式跟踪状态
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
                txtTrackStatus.text = "已锁定 TRACK"
                txtTrackStatus.setTextColor(Color.parseColor("#34D399"))
            }
            autoLock -> {
                setDotColor(dotTrack, "#FBBF24")
                txtTrackStatus.text = "自动待锁"
                txtTrackStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            else -> {
                setDotColor(dotTrack, "#64748B")
                txtTrackStatus.text = "未跟踪"
                txtTrackStatus.setTextColor(Color.parseColor("#CBD5E1"))
            }
        }

        // 左侧自动锁定按钮态
        btnAutoLock.text = if (autoLock) "已开启" else "已关闭"
        btnAutoLock.setBackgroundResource(if (autoLock) R.drawable.bg_hud_btn_green else R.drawable.bg_hud_btn)
        btnAutoLock.setTextColor(Color.parseColor(if (autoLock) "#0F172A" else "#CBD5E1"))

        // 3. 显式电锁 / 伺服状态
        if (!activeModel.hasGimbal) {
            setDotColor(dotLock, "#94A3B8")
            txtLockStatus.text = "捷联固定"
            txtLockStatus.setTextColor(Color.parseColor("#CBD5E1"))
            txtElockTag.text = "无框架"
            txtElockTag.setTextColor(Color.parseColor("#94A3B8"))
            xyPadView.padEnabled = true
        } else {
            val locked = frame?.isElectricLocked ?: true
            val servoLabel = frame?.servoState?.label ?: "已电锁"
            xyPadView.padEnabled = !locked
            if (locked) {
                setDotColor(dotLock, "#FBBF24")
                txtLockStatus.text = servoLabel
                txtLockStatus.setTextColor(Color.parseColor("#FBBF24"))
                txtElockTag.text = "已电锁"
                txtElockTag.setTextColor(Color.parseColor("#FBBF24"))
                btnElock.setBackgroundResource(R.drawable.bg_hud_btn_amber)
                btnElock.setTextColor(Color.parseColor("#0F172A"))
                btnUnlock.setBackgroundResource(R.drawable.bg_hud_btn)
                btnUnlock.setTextColor(Color.parseColor("#E2E8F0"))
            } else {
                setDotColor(dotLock, "#34D399")
                txtLockStatus.text = "已解锁·$servoLabel"
                txtLockStatus.setTextColor(Color.parseColor("#34D399"))
                txtElockTag.text = "已解锁"
                txtElockTag.setTextColor(Color.parseColor("#34D399"))
                btnUnlock.setBackgroundResource(R.drawable.bg_hud_btn_green)
                btnUnlock.setTextColor(Color.parseColor("#0F172A"))
                btnElock.setBackgroundResource(R.drawable.bg_hud_btn)
                btnElock.setTextColor(Color.parseColor("#E2E8F0"))
            }
        }

        // 4. 长短焦镜头回显
        if (activeModel.hasDualLens) {
            val lens = frame?.lensMode ?: AishengProtocol.LensMode.WIDE
            val isTele = lens == AishengProtocol.LensMode.TELE
            txtLensTag.text = if (isTele) "长焦" else "短焦"
            btnWide.setBackgroundResource(if (!isTele) R.drawable.bg_hud_btn_active else R.drawable.bg_hud_btn)
            btnWide.setTextColor(Color.parseColor(if (!isTele) "#0F172A" else "#E2E8F0"))
            btnTele.setBackgroundResource(if (isTele) R.drawable.bg_hud_btn_active else R.drawable.bg_hud_btn)
            btnTele.setTextColor(Color.parseColor(if (isTele) "#0F172A" else "#E2E8F0"))
        }

        // 5. 实时姿态读数
        if (!activeModel.hasGimbal) {
            txtTelPitch.text = "固定"
            txtTelYaw.text = "固定"
        } else if (frame != null) {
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

    private fun appendLog(msg: String) {
        txtLogBar.text = msg
    }
}
