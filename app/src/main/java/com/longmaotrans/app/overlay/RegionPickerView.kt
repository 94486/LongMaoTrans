package com.longmaotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/** 全屏框选识别区域：拖动新建矩形、拖动内部移动；选区外压暗。 */
class RegionPickerView(context: Context) : View(context) {
    var onChange: ((RectF?) -> Unit)? = null

    private var selection: RectF? = null
    private var mode = 0 // 0 none, 1 drawing, 2 moving
    private var anchorX = 0f
    private var anchorY = 0f
    private var grabDx = 0f
    private var grabDy = 0f
    private val density = resources.displayMetrics.density

    private val scrimPaint = Paint().apply { color = 0x990B0D12.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6366F1.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x146366F1 }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC171A21.toInt() }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 13f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val labelRect = RectF()

    fun currentRect(): RectF? = selection?.let { RectF(it) }

    fun setSelection(rect: RectF?) {
        selection = rect?.let { RectF(it) }
        onChange?.invoke(selection?.let { RectF(it) })
        invalidate()
    }

    private fun clampRect(l: Float, t: Float, r: Float, b: Float): RectF {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        return RectF(l.coerceIn(0f, w), t.coerceIn(0f, h), r.coerceIn(0f, w), b.coerceIn(0f, h))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val w = width.toFloat()
        val h = height.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val sel = selection
                val slop = 18f * density
                if (sel != null && x >= sel.left - slop && x <= sel.right + slop && y >= sel.top - slop && y <= sel.bottom + slop) {
                    mode = 2
                    grabDx = (x - sel.left).coerceIn(0f, sel.width())
                    grabDy = (y - sel.top).coerceIn(0f, sel.height())
                } else {
                    mode = 1
                    anchorX = x.coerceIn(0f, w)
                    anchorY = y.coerceIn(0f, h)
                    selection = RectF(anchorX, anchorY, anchorX, anchorY)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 1) {
                    selection = clampRect(min(anchorX, x), min(anchorY, y), max(anchorX, x), max(anchorY, y))
                    onChange?.invoke(selection?.let { RectF(it) })
                    invalidate()
                } else if (mode == 2) {
                    val sel = selection ?: return true
                    val sw = sel.width()
                    val sh = sel.height()
                    val nl = (x - grabDx).coerceIn(0f, max(0f, w - sw))
                    val nt = (y - grabDy).coerceIn(0f, max(0f, h - sh))
                    sel.offsetTo(nl, nt)
                    onChange?.invoke(RectF(sel))
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == 1) {
                    val sel = selection
                    val minSize = 36f * density
                    if (sel == null || sel.width() < minSize || sel.height() < minSize) {
                        selection = null
                        onChange?.invoke(null)
                    } else {
                        onChange?.invoke(RectF(sel))
                    }
                    invalidate()
                }
                mode = 0
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val sel = selection
        if (sel == null || sel.width() < 2f || sel.height() < 2f) {
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
            return
        }
        canvas.drawRect(0f, 0f, w, sel.top, scrimPaint)
        canvas.drawRect(0f, sel.bottom, w, h, scrimPaint)
        canvas.drawRect(0f, sel.top, sel.left, sel.bottom, scrimPaint)
        canvas.drawRect(sel.right, sel.top, w, sel.bottom, scrimPaint)
        canvas.drawRect(sel, fillPaint)
        canvas.drawRect(sel, borderPaint)
        val inset = 3f * density
        canvas.drawRect(sel.left + inset, sel.top + inset, sel.right - inset, sel.bottom - inset, accentPaint)
        // 四角手柄
        val hs = 5f * density
        canvas.drawCircle(sel.left, sel.top, hs, borderPaint.apply { style = Paint.Style.FILL })
        canvas.drawCircle(sel.right, sel.top, hs, borderPaint)
        canvas.drawCircle(sel.left, sel.bottom, hs, borderPaint)
        canvas.drawCircle(sel.right, sel.bottom, hs, borderPaint)
        borderPaint.style = Paint.Style.STROKE
        // 尺寸标签
        val label = "${sel.width().toInt()} × ${sel.height().toInt()}"
        val tw = labelTextPaint.measureText(label)
        val lw = tw + 20f * density
        val lh = 26f * density
        var lx = sel.centerX() - lw * 0.5f
        var ly = sel.top - lh - 8f * density
        if (ly < 8f * density) ly = sel.top + 8f * density
        lx = lx.coerceIn(6f * density, w - lw - 6f * density)
        labelRect.set(lx, ly, lx + lw, ly + lh)
        canvas.drawRoundRect(labelRect, lh * 0.5f, lh * 0.5f, labelBgPaint)
        val fm = labelTextPaint.fontMetrics
        canvas.drawText(label, labelRect.centerX(), labelRect.centerY() - (fm.ascent + fm.descent) * 0.5f, labelTextPaint)
    }
}

/** 识别区域选择浮层（由悬浮服务添加）：顶部提示 + 底部 取消/重选/全屏/完成。 */
class RegionPickerOverlay(
    context: Context,
    initialNorm: RectF?,
    private val onDone: (RectF?) -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val pickerView: RegionPickerView
    private val hintText: TextView
    private val screenW: Int
    private val screenH: Int

    init {
        val size = UiUtils.screenSize(context)
        screenW = size.x
        screenH = size.y
        pickerView = RegionPickerView(context)
        addView(pickerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        hintText = TextView(context).apply {
            text = "拖动框选识别区域，选区外不会被识别"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            background = UiUtils.rounded(0xCC171A21.toInt(), 50f * density)
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        }
        addView(hintText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(54f)
        })

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiUtils.rounded(0xE6171A22.toInt(), 50f * density)
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
        }
        bar.addView(barButton("取消", 0xFFD1D5DB.toInt()) { onCancel() })
        bar.addView(barButton("重选", 0xFFD1D5DB.toInt()) { pickerView.setSelection(null) })
        bar.addView(barButton("全屏", 0xFFD1D5DB.toInt()) { onDone(null) })
        bar.addView(barButton("完成", 0xFF818CF8.toInt(), bold = true) {
            val sel = pickerView.currentRect()
            if (sel == null || sel.width() < 4f || sel.height() < 4f) {
                onDone(null)
            } else {
                onDone(
                    RectF(
                        (sel.left / screenW).coerceIn(0f, 1f),
                        (sel.top / screenH).coerceIn(0f, 1f),
                        (sel.right / screenW).coerceIn(0f, 1f),
                        (sel.bottom / screenH).coerceIn(0f, 1f)
                    )
                )
            }
        })
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(40f)
        })

        pickerView.onChange = { sel ->
            hintText.text = if (sel == null) "拖动框选识别区域，选区外不会被识别"
            else "识别区域 ${sel.width().toInt()} × ${sel.height().toInt()}，松手后可拖动调整"
        }
        if (initialNorm != null) {
            pickerView.post {
                pickerView.setSelection(
                    RectF(
                        initialNorm.left * screenW,
                        initialNorm.top * screenH,
                        initialNorm.right * screenW,
                        initialNorm.bottom * screenH
                    )
                )
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onCancel()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun barButton(label: String, color: Int, bold: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()
}
