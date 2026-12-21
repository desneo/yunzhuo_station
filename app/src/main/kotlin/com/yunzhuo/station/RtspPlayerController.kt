package com.yunzhuo.station

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView

/**
 * 基于 AndroidX Media3 ExoPlayer 的低延迟 RTSP 播放器控制器。
 * 仅在真实导引头模式下启用，断流时自动延迟重连。
 */
@OptIn(UnstableApi::class)
class RtspPlayerController(
    private val context: Context,
    private val playerView: PlayerView,
    private val onStatusChanged: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var currentUrl: String? = null
    private var started = false
    private var sessionToken = 0L
    private var offlineNotified = false

    private val retryRunnable = Runnable {
        val url = currentUrl
        if (started && !url.isNullOrBlank()) {
            startInternal(url, sessionToken)
        }
    }

    fun start(rtspUrl: String) {
        currentUrl = rtspUrl
        started = true
        sessionToken++
        offlineNotified = false
        mainHandler.removeCallbacks(retryRunnable)
        startInternal(rtspUrl, sessionToken)
    }

    fun stop() {
        started = false
        sessionToken++
        offlineNotified = false
        mainHandler.removeCallbacks(retryRunnable)
        releasePlayer()
    }

    private fun startInternal(rtspUrl: String, token: Long) {
        releasePlayer()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(150, 400, 80, 120)
            .build()

        val exo = ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!started || token != sessionToken) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        offlineNotified = false
                        onStatusChanged("RTSP 播放中")
                    }
                    Player.STATE_BUFFERING -> Unit
                    Player.STATE_ENDED -> scheduleRetry(token, "RTSP 流中断，后台重连中")
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!started || token != sessionToken) return
                scheduleRetry(token, "RTSP 连接失败(${error.errorCodeName})，后台重试中")
            }
        })

        val mediaSource = RtspMediaSource.Factory()
            .setForceUseRtpTcp(false)
            .setTimeoutMs(4000L)
            .createMediaSource(MediaItem.fromUri(rtspUrl))

        player = exo
        playerView.player = exo
        exo.setMediaSource(mediaSource)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun scheduleRetry(token: Long, msg: String) {
        if (!started || token != sessionToken) return
        if (!offlineNotified) {
            offlineNotified = true
            onStatusChanged(msg)
        }
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.postDelayed(retryRunnable, 2000L)
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }
}
