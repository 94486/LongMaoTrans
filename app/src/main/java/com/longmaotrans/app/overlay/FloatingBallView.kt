package com.longmaotrans.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/** 悬浮球：渐变圆形 + 「译」字，带状态环（识别中旋转弧、成功/空结果/错误色环、自动模式绿点）。 */
class FloatingBallView(context: Context) : View(context) {
    enum class State { IDLE, BUSY, DONE, EMPTY, ERROR }

    var state: State = State.IDLE
        set(value) {
            field = value
            if (value == State.BUSY) startBusy() else stopBusy()
            if (value == State.DONE || value == State.EMPTY || value == State.ERROR) {
                postDelayed({ if (state == value) { state = State.IDLE } }, 900)
            }
            invalidate()
        }

    var autoActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** 自动模式处于暂停态（琥珀色圆点 + 暂停双竖条）。 */
    var autoPaused: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22FFFFFF }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x38000000 }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val ringRect = RectF()
    private var ringAngle = 0f
    private var pressScale = 1f
    private var busyAnimator: ValueAnimator? = null

    fun setPressScale(scale: Float) {
        pressScale = scale
        invalidate()
    }

    private fun startBusy() {
        if (busyAnimator != null) return
        busyAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                ringAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopBusy() {
        busyAnimator?.cancel()
        busyAnimator = null
    }

    override fun onDetachedFromWindow() {
        stopBusy()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val radius = min(w, h) * 0.5f * 0.68f * pressScale

        // 柔和阴影
        canvas.drawCircle(cx, cy + 1.6f * density, radius + 1.2f * density, shadowPaint)

        // 渐变球体（alpha 必须显式重置为 255，避免上一帧高光/描边留下的低 alpha 让整球变淡）
        fillPaint.shader = makeGradient(cx - radius, cy - radius, cx + radius, cy + radius)
        fillPaint.alpha = 0xFF
        canvas.drawCircle(cx, cy, radius, fillPaint)
        fillPaint.shader = null

        // 顶部高光
        canvas.drawCircle(cx - radius * 0.28f, cy - radius * 0.34f, radius * 0.46f, highlightPaint)

        // 「译」字
        textPaint.textSize = radius * 0.98f
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText("译", cx, baseline, textPaint)

        // 状态环
        val ringRadius = radius + 4.2f * density
        ringRect.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)
        when (state) {
            State.BUSY -> {
                ringPaint.color = 0xF2FFFFFF.toInt()
                ringPaint.strokeWidth = 3.2f * density
                canvas.drawArc(ringRect, ringAngle, 250f, false, ringPaint)
            }
            State.DONE -> {
                ringPaint.color = 0xFF34D399.toInt()
                ringPaint.strokeWidth = 3f * density
                canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
            }
            State.EMPTY -> {
                ringPaint.color = 0xFFFBBF24.toInt()
                ringPaint.strokeWidth = 3f * density
                canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
            }
            State.ERROR -> {
                ringPaint.color = 0xFFF87171.toInt()
                ringPaint.strokeWidth = 3f * density
                canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
            }
            State.IDLE -> {
                if (autoActive) {
                    ringPaint.color = 0xCC34D399.toInt()
                    ringPaint.strokeWidth = 2.6f * density
                    canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
                } else if (autoPaused) {
                    ringPaint.color = 0xCCF59E0B.toInt()
                    ringPaint.strokeWidth = 2.6f * density
                    canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
                } else {
                    ringPaint.color = 0x40FFFFFF
                    ringPaint.strokeWidth = 1.8f * density
                    canvas.drawArc(ringRect, -90f, 360f, false, ringPaint)
                }
            }
        }

        // 自动模式徽标：运行 = 绿点；暂停 = 琥珀色圆点 + 白色暂停双竖条
        if (autoActive || autoPaused) {
            val dx = cx + radius * 0.80f
            val dy = cy - radius * 0.80f
            if (autoPaused) {
                dotPaint.color = 0xFFF59E0B.toInt()
                canvas.drawCircle(dx, dy, 6.0f * density, dotPaint)
                dotPaint.color = Color.WHITE
                val bw = 1.3f * density
                val bh = 3.0f * density
                val gap = 1.2f * density
                canvas.drawRect(dx - gap - bw, dy - bh, dx - gap, dy + bh, dotPaint)
                canvas.drawRect(dx + gap, dy - bh, dx + gap + bw, dy + bh, dotPaint)
            } else {
                dotPaint.color = 0xFF22C55E.toInt()
                canvas.drawCircle(dx, dy, 5.6f * density, dotPaint)
                dotPaint.color = Color.WHITE
                canvas.drawCircle(dx, dy, 2.3f * density, dotPaint)
            }
        }
    }

    private fun makeGradient(l: Float, t: Float, r: Float, b: Float): LinearGradient =
        LinearGradient(l, t, r, b, intArrayOf(0xFF6C74FF.toInt(), 0xFF4F53D8.toInt(), 0xFF3F42B8.toInt()), null, Shader.TileMode.CLAMP)
}
