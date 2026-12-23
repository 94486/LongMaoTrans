package com.longmaotrans.app.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import com.longmaotrans.app.capture.RectI
import com.longmaotrans.app.core.AppLog
import com.longmaotrans.app.core.DisplayStyle
import com.longmaotrans.app.core.SettingsStore
import com.longmaotrans.app.core.WorkMode
import com.longmaotrans.app.pipeline.DisplayBlock
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** 统一管理悬浮球、原位译文层、悬浮卡片、长按菜单与区域选择浮层。 */
class OverlayController(private val context: Context, private val settings: SettingsStore) {
    interface BallListener {
        fun onBallTap()
        fun onBallLongPress()
    }

    interface CardListener {
        fun onCardDismissed()
    }

    private val wm: WindowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    private var ballView: FloatingBallView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var translationView: TranslationOverlayView? = null
    private var translationParams: WindowManager.LayoutParams? = null
    @Volatile
    private var cardView: FloatingCardView? = null

    @Volatile
    private var cardParams: WindowManager.LayoutParams? = null
    private var menuView: FloatingMenuView? = null
    private var regionOverlay: RegionPickerOverlay? = null
    private var hintView: TextView? = null
    private val hideHintRunnable = Runnable { dismissHint() }

    @Volatile
    var screenW: Int = 0
        private set

    @Volatile
    var screenH: Int = 0
        private set

    @Volatile
    private var ballHidden = false

    @Volatile
    private var translationHidden = false

    @Volatile
    private var translationPresent = false

    @Volatile
    private var currentStyle: DisplayStyle = DisplayStyle.OVERLAY

    var cardListener: CardListener? = null

    private var ballListener: BallListener? = null
    private var dragging = false
    private var longPressed = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0

    private val longPressRunnable = Runnable {
        if (dragging || ballListener == null) return@Runnable
        longPressed = true
        ballView?.setPressScale(1f)
        ballView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        ballListener?.onBallLongPress()
    }

    private fun refreshScreenSize() {
        val p = UiUtils.screenSize(context)
        screenW = p.x
        screenH = p.y
    }

    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun baseFlags(): Int =
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    private fun applyCutout(p: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (Build.VERSION.SDK_INT >= 30) p.fitInsetsTypes = 0
    }

    private fun safeUpdate(view: View, params: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private fun safeAdd(view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, params)
        true
    } catch (t: Throwable) {
        AppLog.e("addView failed", t)
        false
    }

    private fun safeRemove(view: View?) {
        if (view == null) return
        try {
            wm.removeView(view)
        } catch (_: Throwable) {
        }
    }

    // ---------------- 悬浮球 ----------------

    @SuppressLint("ClickableViewAccessibility")
    fun showBall(listener: BallListener) {
        if (ballView != null) return
        ballListener = listener
        if (screenW == 0) refreshScreenSize()
        val sizeDp = settings.ballSizeDp.coerceIn(40, 68)
        val size = UiUtils.dp(context, (sizeDp + 16).toFloat())
        val view = FloatingBallView(context)
        val params = WindowManager.LayoutParams(
            size, size,
            overlayType(),
            baseFlags() or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            applyCutout(this)
        }
        var x = settings.ballX
        var y = settings.ballY
        if (x < 0) x = UiUtils.dp(context, 6f)
        if (y < 0) y = screenH / 4
        val minY = UiUtils.dp(context, 28f)
        params.x = x.coerceIn(0, max(0, screenW - size))
        params.y = y.coerceIn(minY, max(minY, screenH - size - UiUtils.dp(context, 36f)))

        val slop = ViewConfiguration.get(context).scaledTouchSlop
        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    longPressed = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    view.setPressScale(0.93f)
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && !longPressed && hypot(dx, dy) > slop * 2) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        view.setPressScale(1f)
                    }
                    if (dragging) {
                        params.x = (startX + dx).toInt().coerceIn(-size / 5, screenW - size + size / 5)
                        params.y = (startY + dy).toInt().coerceIn(0, max(0, screenH - size))
                        safeUpdate(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    view.setPressScale(1f)
                    if (dragging) {
                        dragging = false
                        snapBallToEdge()
                    } else if (!longPressed) {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        ballListener?.onBallTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    view.setPressScale(1f)
                    dragging = false
                    true
                }
                else -> false
            }
        }
        if (safeAdd(view, params)) {
            ballView = view
            ballParams = params
            applyVisibility()
        }
    }

    private fun snapBallToEdge() {
        val params = ballParams ?: return
        val view = ballView ?: return
        val size = params.width
        val margin = UiUtils.dp(context, 6f)
        val targetX = if (params.x + size / 2 < screenW / 2) margin else screenW - size - margin
        val minY = UiUtils.dp(context, 30f)
        val maxY = max(minY, screenH - size - UiUtils.dp(context, 40f))
        val targetY = params.y.coerceIn(minY, maxY)
        val sx = params.x
        val sy = params.y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                params.x = (sx + (targetX - sx) * f).toInt()
                params.y = (sy + (targetY - sy) * f).toInt()
                safeUpdate(view, params)
                if (f >= 0.999f) {
                    settings.ballX = params.x
                    settings.ballY = params.y
                }
            }
            start()
        }
    }

    fun updateBall(state: FloatingBallView.State, autoActive: Boolean, autoPaused: Boolean = false) {
        val v = ballView ?: return
        if (v.autoActive != autoActive) v.autoActive = autoActive
        if (v.autoPaused != autoPaused) v.autoPaused = autoPaused
        if (v.state != state) v.state = state
    }

    fun resetBallState() {
        ballView?.let { if (it.state != FloatingBallView.State.IDLE) it.state = FloatingBallView.State.IDLE }
    }

    // ---------------- 可见性 ----------------

    private fun applyVisibility() {
        ballView?.visibility = if (ballHidden) View.INVISIBLE else View.VISIBLE
        translationView?.visibility =
            if (!translationHidden && translationPresent && currentStyle == DisplayStyle.OVERLAY) View.VISIBLE else View.INVISIBLE
        cardView?.visibility =
            if (!translationHidden && translationPresent && currentStyle == DisplayStyle.CARD) View.VISIBLE else View.INVISIBLE
    }

    fun hideForCapture() {
        dismissHint()
        ballHidden = true
        translationHidden = true
        applyVisibility()
    }

    /** 自绘轻提示：随悬浮层一起隐藏，避免系统 Toast 被截进屏幕后混入 OCR。 */
    fun showHint(text: String) {
        mainHandler.removeCallbacks(hideHintRunnable)
        val existing = hintView
        if (existing != null) {
            existing.text = text
        } else {
            val tv = TextView(context).apply {
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 2
                gravity = Gravity.CENTER
                val padH = UiUtils.dp(context, 14f)
                val padV = UiUtils.dp(context, 8f)
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    cornerRadius = UiUtils.dp(context, 18f).toFloat()
                    setColor(0xFF171A2E.toInt())
                }
            }
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = UiUtils.dp(context, 110f)
                alpha = 0.8f
                applyCutout(this)
            }
            if (safeAdd(tv, p)) {
                hintView = tv
            }
        }
        mainHandler.postDelayed(hideHintRunnable, 1800)
    }

    fun dismissHint() {
        mainHandler.removeCallbacks(hideHintRunnable)
        safeRemove(hintView)
        hintView = null
    }

    fun restoreBall() {
        ballHidden = false
        applyVisibility()
    }

    /** 当前原位层是否还残留未替换的骨架占位（翻译异常中断时用于清理，避免占位长期挂在屏上）。 */
    fun hasSkeletonPanels(): Boolean = translationView?.hasAnySkeleton() == true

    /** 捕获后需重新显示旧译文（例如文本未变化时跳过了重新翻译）。 */
    fun revealTranslation() {
        if (translationPresent) {
            translationHidden = false
            applyVisibility()
        }
    }

    fun hideTranslationNow() {
        translationHidden = true
        applyVisibility()
    }

    // ---------------- 译文渲染 ----------------

    fun showInPlacePrepared(prepared: PreparedOverlay) {
        if (screenW == 0) refreshScreenSize()
        removeCardInternal()
        var view = translationView
        if (view == null) {
            view = TranslationOverlayView(context)
            // 不透明（alpha>0.8）的普通应用悬浮窗在 Android 12+ 会被「不受信任触摸遮挡」拦截；
            // 带 FLAG_NOT_TOUCHABLE 时 Android 16 又会把窗口强制降到 0.8。这里直接使用
            // 0.8 透明窗口 + FLAG_NOT_TOUCHABLE：触摸天然穿透、无需无障碍/隐藏 API；
            // 译文块位移图已由后台线程按捕获帧做亮度预补偿，成屏颜色仍为目标不透明色，无原文残影。
            val alpha = TranslationOverlayView.WINDOW_ALPHA
            val params = WindowManager.LayoutParams(
                screenW, screenH,
                overlayType(),
                baseFlags() or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                this.alpha = alpha
                applyCutout(this)
            }
            if (!safeAdd(view, params)) return
            translationView = view
            translationParams = params
        }
        view.applyPrepared(prepared)
        currentStyle = DisplayStyle.OVERLAY
        translationPresent = true
        translationHidden = false
        ballHidden = false
        applyVisibility()
        ensureWindowAlpha(view, translationParams, TranslationOverlayView.WINDOW_ALPHA)
        view.alpha = 1f
    }

    fun showCard(
        blocks: List<DisplayBlock>,
        mode: WorkMode,
        showOriginal: Boolean,
        fontSizeSp: Int,
        pinholes: Boolean
    ) {
        if (screenW == 0) refreshScreenSize()
        removeInPlaceInternal()
        val text = buildCardText(blocks, showOriginal)
        if (text.isBlank()) return
        var view = cardView
        if (view == null) {
            view = FloatingCardView(context)
            view.onClose = {
                clearTranslation()
                cardListener?.onCardDismissed()
            }
            val params = WindowManager.LayoutParams(
                min(UiUtils.dp(context, 320f), max(UiUtils.dp(context, 160f), screenW - UiUtils.dp(context, 24f))),
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                baseFlags() or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                applyCutout(this)
            }
            view.onDragBy = dragBy@{ dx, dy ->
                val v = cardView ?: return@dragBy
                params.x = (params.x + dx.toInt()).coerceIn(0, max(0, screenW - v.width))
                params.y = (params.y + dy.toInt()).coerceIn(UiUtils.dp(context, 24f), max(UiUtils.dp(context, 24f), screenH - max(1, v.height)))
                safeUpdate(v, params)
            }
            view.onDragEnd = {
                cardParams?.let { p ->
                    settings.cardX = p.x
                    settings.cardY = p.y
                }
            }
            params.alpha = 1f
            if (!safeAdd(view, params)) return
            cardView = view
            cardParams = params
        }
        val params = cardParams ?: return
        val w = min(UiUtils.dp(context, 320f), max(UiUtils.dp(context, 160f), screenW - UiUtils.dp(context, 24f)))
        params.width = w
        if (settings.cardX >= 0 && settings.cardY >= 0) {
            params.x = settings.cardX.coerceIn(0, max(0, screenW - w))
            params.y = settings.cardY.coerceIn(UiUtils.dp(context, 24f), max(UiUtils.dp(context, 24f), screenH / 2))
        } else {
            params.x = screenW - w - UiUtils.dp(context, 8f)
            params.y = screenH / 3
        }
        safeUpdate(view, params)
        view.setContent(text, mode, fontSizeSp, pinholes, settings.cardOpacity)
        currentStyle = DisplayStyle.CARD
        translationPresent = true
        translationHidden = false
        ballHidden = false
        applyVisibility()
        ensureWindowAlpha(view, cardParams, 1f)
        view.alpha = 1f
    }

    private fun ensureWindowAlpha(view: View, params: WindowManager.LayoutParams?, target: Float) {
        if (params != null && abs(params.alpha - target) > 0.001f) {
            params.alpha = target
            safeUpdate(view, params)
        }
    }

    private fun buildCardText(blocks: List<DisplayBlock>, showOriginal: Boolean): String {
        val sb = StringBuilder()
        for (b in blocks) {
            val t = b.text.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append("\n\n")
            if (showOriginal && b.original.isNotBlank()) {
                sb.append(b.original.trim()).append('\n')
            }
            sb.append(t)
        }
        return sb.toString()
    }

    fun clearTranslation() {
        removeInPlaceInternal()
        removeCardInternal()
        translationPresent = false
    }

    private fun removeInPlaceInternal() {
        safeRemove(translationView)
        translationView = null
        translationParams = null
    }

    private fun removeCardInternal() {
        safeRemove(cardView)
        cardView = null
        cardParams = null
    }

    fun hasTranslation(): Boolean = translationPresent

    /** 当前原位译文是否仍出现在抓到的帧中（抓到隐藏前旧帧时返回 true）。 */
    fun frameShowsTranslation(frame: Bitmap): Boolean {
        if (!translationPresent || currentStyle != DisplayStyle.OVERLAY) return false
        return translationView?.frameShowsPanels(frame) ?: false
    }

    /** 当前译文覆盖的屏幕矩形（供自动模式探针避开）。 */
    fun overlayRects(): List<RectI> {
        if (!translationPresent || translationHidden) return emptyList()
        return when (currentStyle) {
            DisplayStyle.OVERLAY -> translationView?.overlayRects() ?: emptyList()
            DisplayStyle.CARD -> {
                val p = cardParams ?: return emptyList()
                val v = cardView ?: return emptyList()
                if (v.width > 0 && v.height > 0) listOf(RectI(p.x, p.y, p.x + v.width, p.y + v.height)) else emptyList()
            }
        }
    }

    /** 译文底板上的针孔探针点（屏幕坐标），自动模式变化检测用。 */
    fun holePoints(): IntArray {
        if (!translationPresent || translationHidden) return IntArray(0)
        return when (currentStyle) {
            DisplayStyle.OVERLAY -> translationView?.holePoints() ?: IntArray(0)
            DisplayStyle.CARD -> {
                val p = cardParams ?: return IntArray(0)
                val v = cardView ?: return IntArray(0)
                v.holePointsScreen(p.x, p.y)
            }
        }
    }

    // ---------------- 菜单 ----------------

    fun showMenu(menu: FloatingMenuView) {
        hideMenu()
        if (screenW == 0) refreshScreenSize()
        val params = WindowManager.LayoutParams(
            screenW, screenH,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            applyCutout(this)
        }
        if (safeAdd(menu, params)) {
            menuView = menu
            menu.playEnterAnimation()
        }
    }

    fun hideMenu() {
        safeRemove(menuView)
        menuView = null
    }

    fun isMenuShowing(): Boolean = menuView != null

    // ---------------- 识别区域选择 ----------------

    fun showRegionPicker(initialNorm: RectF?, onDone: (RectF?) -> Unit, onCancel: () -> Unit) {
        hideRegionPicker()
        refreshScreenSize()
        val overlay = RegionPickerOverlay(
            context, initialNorm,
            onDone = { norm ->
                hideRegionPicker()
                onDone(norm)
            },
            onCancel = {
                hideRegionPicker()
                onCancel()
            }
        )
        val params = WindowManager.LayoutParams(
            screenW, screenH,
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            applyCutout(this)
        }
        if (safeAdd(overlay, params)) {
            regionOverlay = overlay
        } else {
            onCancel()
        }
    }

    fun hideRegionPicker() {
        safeRemove(regionOverlay)
        regionOverlay = null
    }

    fun isRegionPickerShowing(): Boolean = regionOverlay != null

    // ---------------- 生命周期 ----------------

    fun onScreenSizeChanged(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        screenW = w
        screenH = h
        hideMenu()
        hideRegionPicker()
        clearTranslation()
        val v = ballView ?: return
        val p = ballParams ?: return
        val size = p.width
        val minY = UiUtils.dp(context, 28f)
        p.x = p.x.coerceIn(0, max(0, w - size))
        p.y = p.y.coerceIn(minY, max(minY, h - size - UiUtils.dp(context, 36f)))
        safeUpdate(v, p)
    }

    fun destroy() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissHint()
        hideMenu()
        hideRegionPicker()
        clearTranslation()
        safeRemove(ballView)
        ballView = null
        ballParams = null
        ballListener = null
    }
}
