package com.yunzhuo.station

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.hypot
import kotlin.math.min

/**
 * 无回弹圆形二维摇杆（Non-spring-return 2D XY Pad）：
 * - 圆形深色底盘 + 浅色十字准星辅助线 + 外圈四向文字标识（仰/俯/左/右 或 上/下/左/右）
 * - 拖动圆球实时圆形边界裁剪，松手（ACTION_UP）后严格停留在最终位置，禁止自动回弹
 * - 支持双击圆盘/圆球快速平滑归中（220ms 动画）以及外部按钮触发平滑归中
 * - 输出归一化坐标 x ∈ [-1, 1]（左负右正），y ∈ [-1, 1]（俯负仰正）
 */
class NonSpringXyPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface OnPadChangeListener {
        /** 拖动或松手时回调归一化坐标；isFinal=true 表示指针抬起时的最终停留值 */
        fun onPositionChanged(nx: Float, ny: Float, isFinal: Boolean)
        /** 双击圆盘或调用归中时回调 */
        fun onRecenterRequested()
    }

    var listener: OnPadChangeListener? = null
    var padEnabled: Boolean = true
        set(value) {
            field = value
            invalidate()
        }
    var onBlockedTouch: (() -> Unit)? = null

    private var labelUp = "仰"
    private var labelDown = "俯"
    private var labelLeft = "左"
    private var labelRight = "右"

    private var normX: Float = 0f
    private var normY: Float = 0f
    private var dragging: Boolean = false
    private var resetAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#8C64748B")
        strokeWidth = dp(1.8f)
    }
    private val innerDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#3894A3B8")
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(3f)), 0f)
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#40E2E8F0")
        strokeWidth = dp(1f)
    }
    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#A694A3B8")
    }
    private val vectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#E638BDF8")
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val knobFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#DCE0F2FE")
        strokeWidth = dp(2f)
    }
    private val knobGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#8838BDF8")
        strokeWidth = dp(4f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CCCBD5E1")
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var cx = 0f
    private var cy = 0f
    private var outerRadius = 0f
    private var maxKnobRadius = 0f
    private var knobRadius = dp(13f)

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!padEnabled) {
                    onBlockedTouch?.invoke()
                    return true
                }
                dragging = false
                smoothResetToCenter(notifyListener = true)
                return true
            }
        },
    )

    fun setCardinalLabels(up: String, down: String, left: String, right: String) {
        labelUp = up
        labelDown = down
        labelLeft = left
        labelRight = right
        invalidate()
    }

    fun getNormalizedX(): Float = normX
    fun getNormalizedY(): Float = normY

    /**
     * 外部同步设置圆球归一化位置（例如底部俯仰/偏航设定后同步摇杆），不回弹。
     */
    fun setNormalizedPosition(nx: Float, ny: Float, animate: Boolean) {
        var tx = nx.coerceIn(-1f, 1f)
        var ty = ny.coerceIn(-1f, 1f)
        val d = hypot(tx.toDouble(), ty.toDouble()).toFloat()
        if (d > 1f) {
            tx /= d
            ty /= d
        }
        resetAnimator?.cancel()
        if (!animate) {
            normX = tx
            normY = ty
            invalidate()
            return
        }
        val startX = normX
        val startY = normY
        resetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                normX = startX + (tx - startX) * f
                normY = startY + (ty - startY) * f
                invalidate()
            }
            start()
        }
    }

    /**
     * 平滑动画归中至 (0, 0)。
     */
    fun smoothResetToCenter(notifyListener: Boolean = false) {
        setNormalizedPosition(0f, 0f, animate = true)
        if (notifyListener) {
            listener?.onRecenterRequested()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        outerRadius = min(w, h) / 2f - dp(2.5f)
        knobRadius = (outerRadius * 0.19f).coerceIn(dp(11f), dp(16f))
        maxKnobRadius = (outerRadius - knobRadius - dp(3f)).coerceAtLeast(dp(10f))
        bgPaint.shader = RadialGradient(
            cx,
            cy,
            outerRadius.coerceAtLeast(1f),
            intArrayOf(
                Color.parseColor("#6B0F172A"),
                Color.parseColor("#AD0A0F1A"),
                Color.parseColor("#D1020617"),
            ),
            floatArrayOf(0f, 0.76f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (outerRadius <= 0f) return

        // 1. 圆形底盘与外圈描边
        canvas.drawCircle(cx, cy, outerRadius, bgPaint)
        canvas.drawCircle(cx, cy, outerRadius, ringPaint)

        // 2. 内圈 50% 虚线圆与十字准星辅助线
        canvas.drawCircle(cx, cy, maxKnobRadius * 0.52f, innerDashPaint)
        canvas.drawCircle(cx, cy, maxKnobRadius, innerDashPaint)
        val crossExtent = maxKnobRadius + dp(2f)
        canvas.drawLine(cx - crossExtent, cy, cx + crossExtent, cy, crosshairPaint)
        canvas.drawLine(cx, cy - crossExtent, cx, cy + crossExtent, crosshairPaint)

        // 3. 外圈四向文字标识（仰/俯/左/右）
        val fm = labelPaint.fontMetrics
        val textHalfH = (fm.descent - fm.ascent) / 2f - fm.descent
        val inset = outerRadius - dp(11f)
        canvas.drawText(labelUp, cx, cy - inset + textHalfH, labelPaint)
        canvas.drawText(labelDown, cx, cy + inset + textHalfH, labelPaint)
        canvas.drawText(labelLeft, cx - inset, cy + textHalfH, labelPaint)
        canvas.drawText(labelRight, cx + inset, cy + textHalfH, labelPaint)

        // 4. 圆心原点与方向指示线
        val kx = cx + normX * maxKnobRadius
        val ky = cy - normY * maxKnobRadius // 屏幕 Y 向下，仰(normY>0)向上
        canvas.drawCircle(cx, cy, dp(2.8f), centerDotPaint)
        if (hypot((kx - cx).toDouble(), (ky - cy).toDouble()) > dp(2f)) {
            canvas.drawLine(cx, cy, kx, ky, vectorPaint)
        }

        // 5. 可拖动圆形手柄
        val drawR = if (dragging) knobRadius * 1.08f else knobRadius
        knobFillPaint.shader = RadialGradient(
            kx - drawR * 0.25f,
            ky - drawR * 0.25f,
            drawR * 1.25f,
            intArrayOf(
                Color.parseColor(if (padEnabled) "#7DD3FC" else "#94A3B8"),
                Color.parseColor(if (padEnabled) "#0284C7" else "#475569"),
                Color.parseColor(if (padEnabled) "#0C4A6E" else "#1E293B"),
            ),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        )
        if (dragging) {
            canvas.drawCircle(kx, ky, drawR + dp(2.5f), knobGlowPaint)
        }
        canvas.drawCircle(kx, ky, drawR, knobFillPaint)
        canvas.drawCircle(kx, ky, drawR, knobStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (gestureDetector.onTouchEvent(event)) {
            return true
        }
        if (!padEnabled) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                onBlockedTouch?.invoke()
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                resetAnimator?.cancel()
                dragging = true
                updateFromTouch(event.x, event.y, isFinal = false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    updateFromTouch(event.x, event.y, isFinal = false)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    // 关键：松手保持在拖动后的最终位置，禁止自动回弹
                    updateFromTouch(event.x, event.y, isFinal = true)
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(tx: Float, ty: Float, isFinal: Boolean) {
        if (maxKnobRadius <= 0f) return
        var dx = tx - cx
        var dy = ty - cy
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist > maxKnobRadius) {
            val scale = maxKnobRadius / dist
            dx *= scale
            dy *= scale
        }
        normX = (dx / maxKnobRadius).coerceIn(-1f, 1f)
        normY = (-dy / maxKnobRadius).coerceIn(-1f, 1f) // 仰正俯负
        invalidate()
        listener?.onPositionChanged(normX, normY, isFinal)
    }
}
