package com.yunzhuo.station

import android.content.Context
import android.util.AttributeSet
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * 轻量级等比自适应 SurfaceView：
 * 按解码器上报的真实视频分辨率（如 1920x1080）在 G16 16:10 屏幕上居中缩放显示，
 * 不产生拉伸畸变，且跳过高层播放器控件包装层，零拷贝直连 MediaCodec Surface。
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    interface SurfaceListener {
        fun onSurfaceReady(surface: Surface)
        fun onSurfaceDestroyed()
    }

    private var videoWidth: Int = 16
    private var videoHeight: Int = 9
    private var currentSurface: Surface? = null

    var surfaceListener: SurfaceListener? = null
        set(value) {
            field = value
            val s = currentSurface
            if (value != null && s != null && s.isValid) {
                value.onSurfaceReady(s)
            }
        }

    init {
        holder.addCallback(this)
    }

    fun activeSurface(): Surface? = currentSurface?.takeIf { it.isValid }

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        post { requestLayout() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (maxW <= 0 || maxH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = maxW.toFloat() / maxH.toFloat()
        val measuredW: Int
        val measuredH: Int
        if (videoAspect > viewAspect) {
            measuredW = maxW
            measuredH = (maxW / videoAspect).roundToInt().coerceAtMost(maxH)
        } else {
            measuredH = maxH
            measuredW = (maxH * videoAspect).roundToInt().coerceAtMost(maxW)
        }
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        currentSurface = holder.surface
        surfaceListener?.onSurfaceReady(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        currentSurface = holder.surface
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        currentSurface = null
        surfaceListener?.onSurfaceDestroyed()
    }
}
