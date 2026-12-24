package com.yunzhuo.station

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 基于 Android 标准 MediaProjection + VirtualDisplay + MediaRecorder 的整屏录屏前台服务：
 * - 完整录下导引头画面、App HUD 状态、角度与右下角实时时钟（纯视频无麦克风权限）
 * - 使用本机 H.264 硬件编码（G16 命中 c2.qti.avc.encoder），按 16 像素对齐输出原生横屏分辨率
 * - 自动保存至公共相册目录 Movies/YunzhuoStation/REC_<MODEL>_<YYYYMMDD_HHMMSS>.mp4
 */
class ScreenRecordService : Service() {

    interface StateListener {
        fun onRecordingStarted(startElapsedMs: Long, fileName: String)
        fun onRecordingStopped(savedFileName: String?)
        fun onRecordingError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var currentFileName: String? = null
    private var stopping = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection 已由系统停止，安全封尾保存录像")
            stopRecordingInternal(notifyStopped = true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRecording) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val modelTag = intent.getStringExtra(EXTRA_MODEL_TAG) ?: "SEEKER"
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    notifyError("录屏授权无效")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRecording(resultCode, resultData, modelTag)
            }
            ACTION_STOP -> {
                stopRecordingInternal(notifyStopped = true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRecordingInternal(notifyStopped = false)
        super.onDestroy()
    }

    private fun startRecording(resultCode: Int, resultData: Intent, modelTag: String) {
        stopping = false
        try {
            ensureNotificationChannel()
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }

            val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projMgr.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("无法获取 MediaProjection 实例")
            mediaProjection = projection
            projection.registerCallback(projectionCallback, mainHandler)

            val (width, height, dpi) = resolveRecorderSizeAndDpi()
            val fileName = buildOutputFileName(modelTag)
            currentFileName = fileName

            val recorder = createMediaRecorder()
            mediaRecorder = recorder
            recorder.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaRecorder 运行期错误: what=$what, extra=$extra")
                mainHandler.post {
                    stopRecordingInternal(notifyStopped = false)
                    notifyError("录屏编码异常($what/$extra)，已停止")
                }
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(width, height)
            recorder.setVideoFrameRate(VIDEO_FPS)
            recorder.setVideoEncodingBitRate(VIDEO_BITRATE)

            configureOutputTarget(recorder, fileName)
            recorder.prepare()

            virtualDisplay = projection.createVirtualDisplay(
                "YunzhuoScreenRecord",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.surface,
                null,
                mainHandler,
            )

            recorder.start()
            val startedAt = SystemClock.elapsedRealtime()
            isRecording = true
            recordingStartElapsedMs = startedAt
            activeFileName = fileName
            Log.i(TAG, "整屏录屏已启动: ${width}x${height}@${VIDEO_FPS}fps -> $fileName")
            mainHandler.post { stateListener?.onRecordingStarted(startedAt, fileName) }
        } catch (e: Throwable) {
            Log.e(TAG, "启动录屏失败", e)
            cleanupAfterFailure()
            notifyError("启动录屏失败: ${e.message ?: "硬件编码器不可用"}")
        }
    }

    private fun configureOutputTarget(recorder: MediaRecorder, fileName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/YunzhuoStation")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("创建相册录像文件失败")
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: run {
                    contentResolver.delete(uri, null, null)
                    throw IllegalStateException("无法打开录像文件句柄")
                }
            outputUri = uri
            outputPfd = pfd
            recorder.setOutputFile(pfd.fileDescriptor)
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "YunzhuoStation")
            dir.mkdirs()
            val outFile = File(dir, fileName)
            recorder.setOutputFile(outFile.absolutePath)
        }
    }

    private fun stopRecordingInternal(notifyStopped: Boolean) {
        if (stopping) return
        stopping = true

        val wasRecording = isRecording
        val savedName = currentFileName
        isRecording = false
        recordingStartElapsedMs = 0L
        activeFileName = null

        var stopSucceeded = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        val rec = mediaRecorder
        mediaRecorder = null
        if (rec != null) {
            if (wasRecording) {
                stopSucceeded = runCatching {
                    rec.stop()
                    true
                }.onFailure { e ->
                    Log.w(TAG, "停止 MediaRecorder 时异常（可能录制时长过短）: ${e.message}")
                }.getOrDefault(false)
            }
            runCatching { rec.reset() }
            runCatching { rec.release() }
        }

        // 必须在 MediaRecorder.stop()/release() 之后关闭 PFD，确保 MP4 moov 尾部完整落盘
        runCatching { outputPfd?.close() }
        outputPfd = null

        val uri = outputUri
        outputUri = null
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (stopSucceeded) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                runCatching { contentResolver.update(uri, done, null, null) }
            } else {
                runCatching { contentResolver.delete(uri, null, null) }
            }
        }

        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }

        currentFileName = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()

        if (notifyStopped && wasRecording) {
            val finalName = if (stopSucceeded) savedName else null
            mainHandler.post { stateListener?.onRecordingStopped(finalName) }
        }
    }

    private fun cleanupAfterFailure() {
        isRecording = false
        recordingStartElapsedMs = 0L
        activeFileName = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        runCatching { outputPfd?.close() }
        outputPfd = null
        val uri = outputUri
        outputUri = null
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { contentResolver.delete(uri, null, null) }
        }
        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        currentFileName = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun notifyError(msg: String) {
        mainHandler.post { stateListener?.onRecordingError(msg) }
    }

    private fun resolveRecorderSizeAndDpi(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        val dpi: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
            dpi = resources.displayMetrics.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels
            rawH = dm.heightPixels
            dpi = dm.densityDpi
        }
        val screenW = maxOf(rawW, rawH).coerceAtLeast(640)
        val screenH = minOf(rawW, rawH).coerceAtLeast(360)

        val avcCaps = findAvcEncoderCapabilities()
        val maxEncW = minOf(avcCaps?.supportedWidths?.upper ?: 1920, 1920)
        val maxEncH = minOf(avcCaps?.supportedHeights?.upper ?: 1080, 1080)

        // 先按最大支持高度/宽度等比缩放，再向下对齐 16 像素，确保严格不超出高通 khaje_v0 (1920x1088) 上限
        val scale = minOf(1.0, maxEncW.toDouble() / screenW, maxEncH.toDouble() / screenH)
        var targetH = ((screenH * scale).toInt() and 0xFFFFFFF0.toInt()).coerceAtLeast(368)
        var targetW = (((targetH.toDouble() * screenW / screenH).toInt()) and 0xFFFFFFF0.toInt())
            .coerceIn(640, maxEncW and 0xFFFFFFF0.toInt())

        if (avcCaps != null && !avcCaps.isSizeSupported(targetW, targetH)) {
            targetW = 1280
            targetH = 800
        }
        Log.i(TAG, "录屏尺寸适配: 屏幕=${screenW}x${screenH}, 编码上限=${maxEncW}x${maxEncH} -> 输出=${targetW}x${targetH}")
        return Triple(targetW, targetH, dpi)
    }

    private fun findAvcEncoderCapabilities() = runCatching {
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val avcEncoders = infos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }
        val preferred = avcEncoders.firstOrNull { info ->
            val lower = info.name.lowercase(Locale.US)
            !lower.startsWith("c2.android.") && !lower.startsWith("omx.google.")
        } ?: avcEncoders.firstOrNull()
        preferred?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
    }.getOrNull()

    private fun createMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

    private fun buildOutputFileName(modelTag: String): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeModel = modelTag.uppercase(Locale.US).replace(Regex("[^A-Z0-9_-]"), "")
        return "REC_${safeModel.ifEmpty { "SEEKER" }}_$ts.mp4"
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "整屏录屏服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "云卓 G16 导引头控制软件录屏期间保持前台运行"
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("云卓控制端正在录屏")
            .setContentText("点击界面红色按钮或此处停止并保存 MP4")
            .setOngoing(true)
            .addAction(0, "停止录制", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "ScreenRecordService"
        private const val CHANNEL_ID = "yunzhuo_screen_record"
        private const val NOTIFICATION_ID = 2001
        private const val VIDEO_FPS = 30
        private const val VIDEO_BITRATE = 8_000_000

        const val ACTION_START = "com.yunzhuo.station.action.START_RECORD"
        const val ACTION_STOP = "com.yunzhuo.station.action.STOP_RECORD"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_MODEL_TAG = "extra_model_tag"

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var recordingStartElapsedMs: Long = 0L
            private set

        @Volatile
        var activeFileName: String? = null
            private set

        @Volatile
        var stateListener: StateListener? = null
    }
}
