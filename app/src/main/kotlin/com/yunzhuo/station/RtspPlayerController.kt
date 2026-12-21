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

    private val retryRunnable = Runnable {
        val url = currentUrl
        if (started && !url.isNullOrBlank()) {
            startInternal(url)
        }
    }

    fun start(rtspUrl: String) {
        currentUrl = rtspUrl
        started = true
        mainHandler.removeCallbacks(retryRunnable)
        startInternal(rtspUrl)
    }

    fun stop() {
        started = false
        mainHandler.removeCallbacks(retryRunnable)
        releasePlayer()
    }

    private fun startInternal(rtspUrl: String) {
        releasePlayer()
        onStatusChanged("RTSP 连接中...")

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(150, 400, 80, 120)
            .build()

        val exo = ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> onStatusChanged("RTSP 播放中")
                    Player.STATE_BUFFERING -> onStatusChanged("RTSP 缓冲中...")
                    Player.STATE_ENDED -> scheduleRetry("RTSP 流结束，重连中...")
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                scheduleRetry("RTSP 异常(${error.errorCodeName})，2s后重试")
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

    private fun scheduleRetry(msg: String) {
        onStatusChanged(msg)
        mainHandler.removeCallbacks(retryRunnable)
        if (started) {
            mainHandler.postDelayed(retryRunnable, 2000L)
        }
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }
}
