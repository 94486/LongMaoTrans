package com.longmaotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.longmaotrans.app.core.WorkMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 悬浮译文卡片：可拖动、可滚动、文字可选中复制；自动模式下背景带针孔用于变化检测。 */
class FloatingCardView(context: Context) : FrameLayout(context) {
    var onClose: (() -> Unit)? = null
    var onDragBy: ((Float, Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val titleView: TextView
    private val badge: TextView
    private val closeView: TextView
    private val body: TextView
    private val scroll: MaxHeightScrollView
    private val holeView: HoleView
    private val header: LinearLayout
    @Volatile
    private var pinholesEnabled = false
    private val maxScrollHeight: Int = (UiUtils.screenSize(context).y * 0.42f).toInt()

    init {
        clipToPadding = false
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(4f), dp(10f), dp(10f))
        }
        header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(38f)
        }
        titleView = TextView(context).apply {
            text = "译文"
            textSize = 12.5f
            letterSpacing = 0.04f
            setTypeface(typeface, Typeface.BOLD)
        }
        badge = TextView(context).apply {
            textSize = 10f
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
        }
        closeView = TextView(context).apply {
            text = "×"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(dp(12f), 0, dp(8f), dp(2f))
            setOnClickListener { onClose?.invoke() }
        }
        header.addView(titleView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        header.addView(badge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        header.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(closeView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38f)))

        scroll = MaxHeightScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            this.maxHeight = maxScrollHeight
        }
        body = TextView(context).apply {
            textSize = 14f
            setLineSpacing(dp(3f).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(dp(2f), dp(2f), dp(4f), dp(4f))
        }
        scroll.addView(body)
        content.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        holeView = HoleView(context)
        addView(holeView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        attachDrag(header)
        attachDrag(badge)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(v: View) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var lastRawX = 0f
        var lastRawY = 0f
        var moved = false
        v.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - lastRawX
                    val dy = ev.rawY - lastRawY
                    if (!moved && (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop)) moved = true
                    if (moved) {
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        onDragBy?.invoke(dx, dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) onDragEnd?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    fun setContent(text: String, mode: WorkMode, fontSizeSp: Int, pinholes: Boolean, cardOpacity: Float = 0.95f) {
        val isGame = mode == WorkMode.GAME
        val baseColor = if (isGame) 0x00181A28 else 0x00FFFFFF
        val alpha = (cardOpacity.coerceIn(0.4f, 1f) * 255f).toInt().coerceIn(102, 255)
        val bg = baseColor or (alpha shl 24)
        val fg = if (isGame) 0xFFF4F5FA.toInt() else 0xFF17191F.toInt()
        val titleColor = if (isGame) 0xFFA2A8BC.toInt() else 0xFF747988.toInt()
        val borderColor = if (isGame) 0x30FFFFFF else 0x22000000
        background = UiUtils.roundedStroke(bg, 20f * density, max(1, (1f * density).toInt()), borderColor)
        titleView.setTextColor(titleColor)
        closeView.setTextColor(titleColor)
        body.setTextColor(fg)
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (fontSizeSp > 0) fontSizeSp.toFloat() else 14f)
        body.text = text
        badge.text = if (isGame) "游戏" else "漫画"
        badge.setTextColor(if (isGame) 0xFFC7CEFF.toInt() else 0xFF4F53D8.toInt())
        badge.background = UiUtils.rounded(if (isGame) 0x26FFFFFF else 0x1F4F53D8, 50f * density)
        pinholesEnabled = pinholes
        holeView.setEnabledPinholes(pinholes)
        scroll.scrollTo(0, 0)
        post { holeView.invalidate() }
    }

    fun holePointsScreen(offsetX: Int, offsetY: Int): IntArray {
        if (!pinholesEnabled) return IntArray(0)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return IntArray(0)
        var spacing = 8f
        val area = w.toDouble() * h
        if (area / (spacing * spacing) > 1200) spacing = sqrt(area / 1200.0).toFloat()
        val pts = ArrayList<Int>(1600)
        var y = spacing * 0.5f
        while (y < h) {
            var x = spacing * 0.5f
            while (x < w) {
                pts.add(offsetX + x.toInt())
                pts.add(offsetY + y.toInt())
                x += spacing
            }
            y += spacing
        }
        return pts.toIntArray()
    }

    private class HoleView(context: Context) : View(context) {
        private var enabled = false
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 1.5f
        }

        fun setEnabledPinholes(v: Boolean) {
            enabled = v
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (!enabled || width <= 0 || height <= 0) return
            var spacing = 8f
            val area = width.toDouble() * height
            if (area / (spacing * spacing) > 1200) spacing = sqrt(area / 1200.0).toFloat()
            val pts = ArrayList<Float>(2400)
            var y = spacing * 0.5f
            while (y < height) {
                var x = spacing * 0.5f
                while (x < width) {
                    pts.add(x)
                    pts.add(y)
                    x += spacing
                }
                y += spacing
            }
            if (pts.isNotEmpty()) {
                canvas.drawPoints(pts.toFloatArray(), clearPaint)
            }
        }
    }

    private class MaxHeightScrollView(context: Context) : ScrollView(context) {
        var maxHeight: Int = Int.MAX_VALUE

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val spec = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, spec)
        }
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()
}
