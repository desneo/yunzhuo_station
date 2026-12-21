package com.yunzhuo.station

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.yunzhuo.station.protocol.AishengProtocol
import com.yunzhuo.station.protocol.VirtualSeekerEngine
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 虚拟协议仿真模式下的 16:9 实时航拍导引头模拟视频视图。
 * 画面随 104 字节遥测中的俯仰/偏航角、长短焦镜头、目标检测与自动锁定状态实时联动。
 */
class VirtualVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    @Volatile
    private var snapshot: VirtualSeekerEngine.SceneSnapshot? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val skyPaint = Paint()
    private val groundPaint = Paint()
    private val mountainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BF2A3A42")
        style = Paint.Style.FILL
    }
    private val mountainPath = Path()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24B4D2B9")
        strokeWidth = dp(1f)
    }
    private val uavBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF0F172A")
        style = Paint.Style.FILL
    }
    private val uavWingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE2E8F0")
        strokeWidth = dp(1.5f)
    }
    private val detectBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFEF4444")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val detectTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFEF4444")
        textSize = dp(11f)
        isFakeBoldText = true
    }
    private val lockBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
    }
    private val lockTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF34D399")
        textSize = dp(11.5f)
        isFakeBoldText = true
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
    }
    private val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C8E2E8F0")
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateSnapshot(scene: VirtualSeekerEngine.SceneSnapshot?) {
        snapshot = scene
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val s = snapshot
        val pitch = s?.pitchDeg ?: 0f
        val yaw = s?.yawDeg ?: 0f
        val isTele = s != null && s.model.hasDualLens && s.lensMode == AishengProtocol.LensMode.TELE
        val zoom = if (isTele) 2.4f else 1.0f

        val cx = w * 0.5f
        val cy = h * 0.5f
        val horizonY = (cy + pitch * dp(3.6f) * zoom).coerceIn(-h * 0.6f, h * 1.6f)

        // 天空
        val skyBottom = horizonY.coerceAtLeast(1f)
        skyPaint.shader = LinearGradient(
            0f, 0f, 0f, skyBottom,
            intArrayOf(Color.parseColor("#1E3A5F"), Color.parseColor("#4B7AA1"), Color.parseColor("#9DB9CC")),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP,
        )
        if (horizonY > 0f) {
            canvas.drawRect(0f, 0f, w, horizonY.coerceAtMost(h), skyPaint)
        }

        // 地面
        val gndTop = horizonY.coerceAtLeast(0f)
        if (gndTop < h) {
            groundPaint.shader = LinearGradient(
                0f, gndTop, 0f, h,
                intArrayOf(Color.parseColor("#5A6B58"), Color.parseColor("#3B4A3D"), Color.parseColor("#202B24")),
                floatArrayOf(0f, 0.35f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, gndTop, w, h, groundPaint)
        }

        // 远山剪影
        val yawShift = -yaw * dp(4.5f) * zoom
        mountainPath.reset()
        mountainPath.moveTo(0f, horizonY)
        val step = dp(20f)
        var x = 0f
        while (x <= w + step) {
            val wx = (x - yawShift) / (dp(95f) * zoom)
            val ridge = (sin(wx.toDouble()) * dp(15f) + cos(wx.toDouble() * 2.3) * dp(9f)).toFloat()
            mountainPath.lineTo(x, horizonY - abs(ridge))
            x += step
        }
        mountainPath.lineTo(w, horizonY)
        mountainPath.close()
        canvas.drawPath(mountainPath, mountainPaint)

        // 地面透视网格
        for (i in 1..7) {
            val frac = (i / 7.0).pow(1.8).toFloat()
            val y = horizonY + frac * (h - horizonY + dp(90f))
            if (y in 0f..h) {
                canvas.drawLine(0f, y, w, y, gridPaint)
            }
        }
        for (j in -8..8) {
            val topX = cx + yawShift * 0.4f + j * dp(40f) * zoom
            val botX = cx + yawShift * 1.4f + j * dp(140f) * zoom
            canvas.drawLine(topX, horizonY, botX, h, gridPaint)
        }

        // 模拟目标、检测框与锁定波门
        if (s != null) {
            s.targets.forEachIndexed { idx, tg ->
                if (!tg.visible) return@forEachIndexed
                val tx = tg.screenXNorm * w
                val ty = tg.screenYNorm * h
                val bw = tg.widthNorm * w
                val bh = tg.heightNorm * h

                // 无人机轮廓
                val wing = dp(10f) * zoom
                canvas.drawLine(tx - wing, ty, tx + wing, ty, uavWingPaint)
                canvas.drawLine(tx, ty - wing * 0.38f, tx, ty + wing * 0.45f, uavWingPaint)
                canvas.drawCircle(tx, ty, dp(2.6f) * zoom, uavBodyPaint)

                val isLockedThis = s.trackingValid && idx == s.lockedTargetIndex
                if (s.detectionEnabled && !isLockedThis) {
                    canvas.drawRect(tx - bw / 2f, ty - bh / 2f, tx + bw / 2f, ty + bh / 2f, detectBoxPaint)
                    canvas.drawText(
                        "${tg.id} ${(tg.confidence * 100f).roundToInt()}%",
                        tx - bw / 2f,
                        ty - bh / 2f - dp(4f),
                        detectTextPaint,
                    )
                }

                if (isLockedThis) {
                    val gw = bw * 1.18f
                    val gh = bh * 1.18f
                    val x0 = tx - gw / 2f
                    val y0 = ty - gh / 2f
                    val c = dp(9f)
                    // 四角锁定波门
                    canvas.drawLine(x0, y0, x0 + c, y0, lockBoxPaint)
                    canvas.drawLine(x0, y0, x0, y0 + c, lockBoxPaint)
                    canvas.drawLine(x0 + gw - c, y0, x0 + gw, y0, lockBoxPaint)
                    canvas.drawLine(x0 + gw, y0, x0 + gw, y0 + c, lockBoxPaint)
                    canvas.drawLine(x0, y0 + gh, x0 + c, y0 + gh, lockBoxPaint)
                    canvas.drawLine(x0, y0 + gh - c, x0, y0 + gh, lockBoxPaint)
                    canvas.drawLine(x0 + gw - c, y0 + gh, x0 + gw, y0 + gh, lockBoxPaint)
                    canvas.drawLine(x0 + gw, y0 + gh - c, x0 + gw, y0 + gh, lockBoxPaint)
                    canvas.drawText(
                        "LOCK · TRACK ${(tg.confidence * 100f).roundToInt()}%",
                        x0,
                        y0 - dp(5f),
                        lockTextPaint,
                    )
                }
            }

            // 瞄准十字（平台头居中，捷联头随光标移动）
            val rx = if (s.model.hasGimbal) cx else s.cursorXNorm * w
            val ry = if (s.model.hasGimbal) cy else s.cursorYNorm * h
            val gap = dp(7f)
            val arm = dp(19f)
            reticlePaint.color = if (s.model.hasGimbal) {
                Color.parseColor("#B8F1F5F9")
            } else {
                Color.parseColor("#EBFACC15")
            }
            canvas.drawLine(rx - arm, ry, rx - gap, ry, reticlePaint)
            canvas.drawLine(rx + gap, ry, rx + arm, ry, reticlePaint)
            canvas.drawLine(rx, ry - arm, rx, ry - gap, reticlePaint)
            canvas.drawLine(rx, ry + gap, rx, ry + arm, reticlePaint)

            val lensLabel = when {
                !s.model.hasDualLens -> "虚拟仿真视频 · 捷联单光"
                isTele -> "虚拟仿真视频 · 长焦 (TELE 2.4x)"
                else -> "虚拟仿真视频 · 短焦 (WIDE 1.0x)"
            }
            canvas.drawText(lensLabel, cx, dp(52f), watermarkPaint)
        }
    }
}
