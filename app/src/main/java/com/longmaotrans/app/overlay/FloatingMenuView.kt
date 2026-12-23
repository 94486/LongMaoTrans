package com.longmaotrans.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.longmaotrans.app.R
import com.longmaotrans.app.core.DisplayStyle
import com.longmaotrans.app.core.SettingsStore
import com.longmaotrans.app.core.TriggerMode
import com.longmaotrans.app.core.WorkMode
import kotlin.math.max

/** 长按悬浮球弹出的居中菜单面板：模式切换与快捷操作。 */
class FloatingMenuView(
    context: Context,
    private val settings: SettingsStore,
    private val cb: Callbacks,
    private val hasTranslation: Boolean = false
) : FrameLayout(context) {
    interface Callbacks {
        fun onClose()
        fun onTriggerChanged(mode: TriggerMode)
        fun onWorkModeChanged(mode: WorkMode)
        fun onDisplayChanged(style: DisplayStyle)
        fun onTranslateNow()
        fun onPickRegion()
        fun onClearRegion()
        fun onHideTranslation()
        fun onOpenSettings()
        fun onExit()
    }

    private val density = resources.displayMetrics.density
    private val panel: LinearLayout
    private val container: ScrollView

    init {
        setBackgroundColor(0x990B0D12.toInt())
        setOnClickListener { cb.onClose() }
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(8f))
            background = UiUtils.rounded(0xFFFFFFFF.toInt(), dp(24f).toFloat())
            isClickable = true
        }
        val realSize = UiUtils.screenSize(context)
        val screenW = realSize.x
        val screenH = realSize.y
        val panelW = minOf(screenW - dp(32f), max(dp(260f), dp(380f)))
        container = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxH = (screenH * 0.86f).toInt()
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = UiUtils.rounded(0xFFFFFFFF.toInt(), dp(24f).toFloat())
            clipToOutline = true
            addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        val lp = LayoutParams(panelW, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        addView(container, lp)

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12f))
        }
        header.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_brand_mark)
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        header.addView(TextView(context).apply {
            text = "龙猫翻译"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF17191F.toInt())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(10f)
        })
        panel.addView(header)

        panel.addView(segmentRow("触发方式", listOf(
            TriggerMode.MANUAL.key to "手动点击",
            TriggerMode.AUTO.key to "自动识别"
        ), settings.triggerMode.key, topMarginDp = 0f) { key ->
            cb.onTriggerChanged(TriggerMode.from(key))
        })
        panel.addView(segmentRow("工作模式", listOf(
            WorkMode.GAME.key to "游戏模式",
            WorkMode.MANGA.key to "漫画阅读"
        ), settings.workMode.key, topMarginDp = 8f) { key ->
            cb.onWorkModeChanged(WorkMode.from(key))
        })
        panel.addView(segmentRow("译文显示", listOf(
            DisplayStyle.OVERLAY.key to "原位覆盖",
            DisplayStyle.CARD.key to "悬浮卡片"
        ), settings.displayStyle.key, topMarginDp = 8f) { key ->
            cb.onDisplayChanged(DisplayStyle.from(key))
        })

        val topDivider = divider()
        (topDivider.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12f)
        panel.addView(topDivider)
        panel.addView(actionRow("立即翻译", 0xFF4F53D8.toInt(), bold = true) {
            cb.onTranslateNow()
        })
        if (settings.regionNorm != null) {
            panel.addView(divider())
            panel.addView(actionRow("恢复全屏识别", 0xFF17191F.toInt()) {
                cb.onClearRegion()
            })
        }
        panel.addView(divider())
        panel.addView(actionRow("框选识别区域", 0xFF17191F.toInt()) {
            cb.onPickRegion()
        })
        panel.addView(divider())
        panel.addView(actionRow("隐藏译文", if (hasTranslation) 0xFF17191F.toInt() else 0xFFB9BDC8.toInt(), enabled = hasTranslation) {
            if (hasTranslation) cb.onHideTranslation()
        })
        panel.addView(divider())
        panel.addView(actionRow("打开设置", 0xFF17191F.toInt()) {
            cb.onOpenSettings()
        })
        panel.addView(divider())
        panel.addView(actionRow("退出悬浮窗", 0xFFD24040.toInt()) {
            cb.onExit()
        })
    }

    fun playEnterAnimation() {
        container.alpha = 0f
        container.scaleX = 0.92f
        container.scaleY = 0.92f
        container.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun segmentRow(
        label: String,
        options: List<Pair<String, String>>,
        selected: String,
        topMarginDp: Float = 0f,
        onSelect: (String) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(0xFF7A7F8C.toInt())
        }, LinearLayout.LayoutParams(dp(64f), LinearLayout.LayoutParams.WRAP_CONTENT))
        row.addView(SegmentedRow(context, options, selected, onSelect), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topMarginDp) }
        return row
    }

    private fun actionRow(text: String, color: Int, bold: Boolean = false, enabled: Boolean = true, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 14.5f
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(12f), dp(2f), dp(12f))
            isClickable = enabled
            isEnabled = enabled
            setOnClickListener { onClick() }
        }.also {
            it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun divider(): View = View(context).apply {
        setBackgroundColor(0xFFEEEDE8.toInt())
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, max(1, dp(1f)))
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private class SegmentedRow(
        context: Context,
        options: List<Pair<String, String>>,
        selected: String,
        private val onSelect: (String) -> Unit
    ) : LinearLayout(context) {
        private val d = resources.displayMetrics.density
        private val items = ArrayList<Pair<TextView, String>>()

        init {
            orientation = HORIZONTAL
            background = UiUtils.rounded(0xFFF1F0EC.toInt(), dp(11f).toFloat())
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
            for ((key, label) in options) {
                val tv = TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    textSize = 13f
                    setPadding(0, dp(8f), 0, dp(8f))
                    isClickable = true
                    setOnClickListener {
                        applySelection(key)
                        onSelect(key)
                    }
                }
                addView(tv, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                items.add(tv to key)
            }
            applySelection(selected)
        }

        private fun applySelection(selected: String) {
            for ((tv, key) in items) {
                val sel = key == selected
                tv.background = if (sel) UiUtils.rounded(0xFF4F53D8.toInt(), dp(9f).toFloat()) else null
                tv.setTextColor(if (sel) Color.WHITE else 0xFF565B67.toInt())
                tv.setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        private fun dp(v: Float): Int = (v * d + 0.5f).toInt()
    }
}
