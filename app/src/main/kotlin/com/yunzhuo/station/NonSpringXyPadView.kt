package com.yunzhuo.station

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 长方形无回弹二维摇杆（Non-spring-return Rectangular 2D XY Pad）：
 * - 圆角长方形半透明底盘（贴合 16:10 图像视场比例）+ 虚线取景参考框 + 十字准星辅助线
 * - 四边外缘保留 仰/俯/左/右（捷联为 上/下/左/右）文字标识
 * - 拖动圆球执行矩形轴向边界裁剪，松手（ACTION_UP）严格停留在最终位置，禁止自动回弹
 * - 支持双击面板/圆球快速平滑归中（220ms 动画）及外部按钮触发平滑归中
 * - 输出归一化坐标 x ∈ [-1, 1]（左负右正），y ∈ [-1, 1]（俯负仰正）
 */
class NonSpringXyPadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface OnPadChangeListener {
        fun onPositionChanged(nx: Float, ny: Float, isFinal: Boolean)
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
    val isDragging: Boolean
        get() = dragging
    private var resetAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val outerRect = RectF()
    private val travelRect = RectF()
    private val innerRefRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#8C94A3B8")
        strokeWidth = dp(1.5f)
    }
    private val travelGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#38E2E8F0")
        strokeWidth = dp(1f)
    }
    private val innerDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#52E2E8F0")
        strokeWidth = dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(3f)), 0f)
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#52F1F5F9")
        strokeWidth = dp(1f)
    }
    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#B8E2E8F0")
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
        color = Color.parseColor("#F0F8FAFC")
        textSize = dp(11.5f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(dp(3f), 0f, dp(1f), Color.parseColor("#E6020617"))
    }

    private var cx = 0f
    private var cy = 0f
    private var maxHalfX = 0f
    private var maxHalfY = 0f
    private var knobRadius = dp(12f)
    private val cornerRadius = dp(11f)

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

    fun setNormalizedPosition(nx: Float, ny: Float, animate: Boolean) {
        val tx = nx.coerceIn(-1f, 1f)
        val ty = ny.coerceIn(-1f, 1f)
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
        val pad = dp(2f)
        outerRect.set(pad, pad, w - pad, h - pad)

        knobRadius = (min(w, h) * 0.115f).coerceIn(dp(11f), dp(16f))
        maxHalfX = (w / 2f - knobRadius - dp(6f)).coerceAtLeast(dp(10f))
        maxHalfY = (h / 2f - knobRadius - dp(6f)).coerceAtLeast(dp(10f))

        travelRect.set(cx - maxHalfX, cy - maxHalfY, cx + maxHalfX, cy + maxHalfY)
        innerRefRect.set(
            cx - maxHalfX * 0.52f,
            cy - maxHalfY * 0.52f,
            cx + maxHalfX * 0.52f,
            cy + maxHalfY * 0.52f,
        )

        bgPaint.shader = RadialGradient(
            cx,
            cy,
            max(w, h) * 0.6f,
            intArrayOf(
                Color.parseColor("#1F0F172A"),
                Color.parseColor("#2E0A0F1A"),
                Color.parseColor("#47020617"),
            ),
            floatArrayOf(0f, 0.76f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (outerRect.isEmpty) return

        // 1. 圆角长方形半透明底盘与外框
        canvas.drawRoundRect(outerRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(outerRect, cornerRadius, cornerRadius, borderPaint)

        // 2. 内框虚线取景参考矩形、有效行程框与十字准星辅助线
        canvas.drawRoundRect(travelRect, dp(6f), dp(6f), travelGuidePaint)
        canvas.drawRoundRect(innerRefRect, dp(5f), dp(5f), innerDashPaint)
        canvas.drawLine(travelRect.left, cy, travelRect.right, cy, crosshairPaint)
        canvas.drawLine(cx, travelRect.top, cx, travelRect.bottom, crosshairPaint)

        // 3. 四边外缘文字标识（仰/俯/左/右）
        val fm = labelPaint.fontMetrics
        val textHalfH = (fm.descent - fm.ascent) / 2f - fm.descent
        canvas.drawText(labelUp, cx, outerRect.top + dp(11.5f) + textHalfH, labelPaint)
        canvas.drawText(labelDown, cx, outerRect.bottom - dp(10.5f) + textHalfH, labelPaint)
        canvas.drawText(labelLeft, outerRect.left + dp(11.5f), cy + textHalfH, labelPaint)
        canvas.drawText(labelRight, outerRect.right - dp(11.5f), cy + textHalfH, labelPaint)

        // 4. 中心原点与方向指示线
        val kx = cx + normX * maxHalfX
        val ky = cy - normY * maxHalfY
        canvas.drawCircle(cx, cy, dp(2.6f), centerDotPaint)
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
                    // 松手保持最终拖动位置，禁止自动回弹
                    updateFromTouch(event.x, event.y, isFinal = true)
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(tx: Float, ty: Float, isFinal: Boolean) {
        if (maxHalfX <= 0f || maxHalfY <= 0f) return
        val dx = (tx - cx).coerceIn(-maxHalfX, maxHalfX)
        val dy = (ty - cy).coerceIn(-maxHalfY, maxHalfY)
        normX = (dx / maxHalfX).coerceIn(-1f, 1f)
        normY = (-dy / maxHalfY).coerceIn(-1f, 1f)
        invalidate()
        listener?.onPositionChanged(normX, normY, isFinal)
    }
}
