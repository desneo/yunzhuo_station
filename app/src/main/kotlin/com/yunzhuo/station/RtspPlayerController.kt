package com.yunzhuo.station

import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.yunzhuo.station.protocol.RtpVideoDepacketizer
import com.yunzhuo.station.protocol.RtspSdpParser

/**
 * 超低延迟 RTSP 视频播放控制器：
 * 串联 LowLatencyRtspClient + LowLatencyMediaCodecDecoder + AspectRatioSurfaceView，
 * 具备 sessionToken 竞态防护、Surface 生命周期同步、仅状态跳变弹窗与断流自动重连。
 */
class RtspPlayerController(
    private val surfaceView: AspectRatioSurfaceView,
    private val onStatusChanged: (String) -> Unit,
    private val onVideoStats: (VideoStats?) -> Unit = {},
) {
    data class VideoStats(
        val transport: String,
        val codec: String,
        val fps: Int,
        val pipelineMs: Int,
        val decoderName: String,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pipelineLock = Any()
    private var rtspClient: LowLatencyRtspClient? = null
    @Volatile
    private var decoder: LowLatencyMediaCodecDecoder? = null
    @Volatile
    private var activeSurface: Surface? = null

    private var currentUrl: String? = null
    private var currentTransport: ConfigStore.RtspTransport = ConfigStore.RtspTransport.AUTO
    private var started = false
    private var sessionToken = 0L
    private var offlineNotified = false

    private val retryRunnable = Runnable {
        val url = currentUrl
        if (started && !url.isNullOrBlank()) {
            startInternal(url, currentTransport, sessionToken)
        }
    }

    init {
        surfaceView.surfaceListener = object : AspectRatioSurfaceView.SurfaceListener {
            override fun onSurfaceReady(surface: Surface) {
                activeSurface = surface
                val url = currentUrl
                if (started && !url.isNullOrBlank() && rtspClient == null) {
                    startInternal(url, currentTransport, sessionToken)
                }
            }

            override fun onSurfaceDestroyed() {
                activeSurface = null
                releasePipeline()
            }
        }
        activeSurface = surfaceView.activeSurface()
    }

    fun start(rtspUrl: String, transport: ConfigStore.RtspTransport = ConfigStore.RtspTransport.AUTO) {
        currentUrl = rtspUrl
        currentTransport = transport
        started = true
        sessionToken++
        offlineNotified = false
        mainHandler.removeCallbacks(retryRunnable)
        onVideoStats(null)

        if (activeSurface?.isValid == true) {
            startInternal(rtspUrl, transport, sessionToken)
        } else {
            releasePipeline()
        }
    }

    fun stop() {
        started = false
        sessionToken++
        offlineNotified = false
        mainHandler.removeCallbacks(retryRunnable)
        releasePipeline()
        onVideoStats(null)
    }

    private fun startInternal(rtspUrl: String, transport: ConfigStore.RtspTransport, token: Long) {
        releasePipeline()
        val surface = activeSurface?.takeIf { it.isValid } ?: return

        val client = LowLatencyRtspClient(
            rtspUrl = rtspUrl,
            transportMode = transport,
            listener = object : LowLatencyRtspClient.Listener {
                override fun onVideoTrackReady(track: RtspSdpParser.VideoTrackInfo, activeTransport: String) {
                    if (!started || token != sessionToken) return
                    val dec = LowLatencyMediaCodecDecoder(
                        codecType = track.codec,
                        initialCsdUnits = track.csdUnits,
                        surface = surface,
                        onVideoSizeChanged = { w, h ->
                            if (started && token == sessionToken) {
                                surfaceView.setVideoSize(w, h)
                            }
                        },
                        onStats = { fps, avgMs, decName ->
                            mainHandler.post {
                                if (!started || token != sessionToken) return@post
                                onVideoStats(
                                    VideoStats(
                                        transport = activeTransport,
                                        codec = track.codec.label,
                                        fps = fps,
                                        pipelineMs = avgMs,
                                        decoderName = decName,
                                    )
                                )
                            }
                        },
                        onFatalError = { reason ->
                            mainHandler.post {
                                scheduleRetry(token, "$reason，后台重连中")
                            }
                        },
                    )
                    if (dec.start()) {
                        var replaced: LowLatencyMediaCodecDecoder? = null
                        val accepted = synchronized(pipelineLock) {
                            if (started && token == sessionToken && activeSurface?.isValid == true) {
                                replaced = decoder
                                decoder = dec
                                true
                            } else {
                                false
                            }
                        }
                        replaced?.stop()
                        if (!accepted) {
                            dec.stop()
                            return
                        }
                        mainHandler.post {
                            if (!started || token != sessionToken) return@post
                            offlineNotified = false
                            onStatusChanged("低延迟 RTSP 播放中 (${track.codec.label}/$activeTransport)")
                        }
                    }
                }

                override fun onAccessUnit(au: RtpVideoDepacketizer.AccessUnit) {
                    if (!started || token != sessionToken) return
                    decoder?.enqueueAccessUnit(au)
                }

                override fun onDisconnected(reason: String) {
                    mainHandler.post {
                        scheduleRetry(token, "$reason，后台重连中")
                    }
                }
            },
        )
        rtspClient = client
        client.start()
    }

    private fun scheduleRetry(token: Long, msg: String) {
        if (!started || token != sessionToken) return
        releasePipeline()
        onVideoStats(null)
        if (!offlineNotified) {
            offlineNotified = true
            onStatusChanged(msg)
        }
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.postDelayed(retryRunnable, 2000L)
    }

    private fun releasePipeline() {
        val oldClient: LowLatencyRtspClient?
        val oldDecoder: LowLatencyMediaCodecDecoder?
        synchronized(pipelineLock) {
            oldClient = rtspClient
            rtspClient = null
            oldDecoder = decoder
            decoder = null
        }
        oldClient?.stop()
        oldDecoder?.stop()
    }
}
