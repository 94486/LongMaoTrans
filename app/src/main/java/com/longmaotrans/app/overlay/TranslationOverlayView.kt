package com.longmaotrans.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.view.View
import android.view.animation.LinearInterpolator
import com.longmaotrans.app.capture.RectI
import kotlin.math.abs

/**
 * 原位译文显示层：只负责把后台线程预先渲染好的译文块位图绘制出来，
 * 并在自动模式下用 1px CLEAR 点打孔（让探针读到下层真实像素）。
 * 所有采样、排版、亮度预补偿都在 [TranslationRenderer] 中离线完成，不阻塞主线程。
 *
 * 译文尚未到达的块会以骨架占位面板显示，这里用两个同底色的位图交替实现轻微的
 * “呼吸”效果（只变骨架条明暗，不会透出下层原文）。
 */
class TranslationOverlayView(context: Context) : View(context) {
    companion object {
        /** 原位覆盖窗口 alpha：0.8 是 Android 触摸穿透允许的最大遮挡不透明度。 */
        const val WINDOW_ALPHA = TranslationRenderer.WINDOW_ALPHA
    }

    @Volatile
    private var panels: List<PreparedOverlay.Panel> = emptyList()

    @Volatile
    private var holeXY: IntArray = IntArray(0)
    private var holePts: FloatArray = FloatArray(0)

    private val clearPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        strokeWidth = 1f
    }

    private var pulseAnimator: ValueAnimator? = null
    private var pulseBright = true

    fun applyPrepared(prepared: PreparedOverlay) {
        panels = prepared.blocks
        holeXY = prepared.holeXY
        holePts = prepared.holePts
        syncPulse()
        invalidate()
    }

    fun clear() {
        panels = emptyList()
        holeXY = IntArray(0)
        holePts = FloatArray(0)
        syncPulse()
        invalidate()
    }

    private fun syncPulse() {
        val hasSkeleton = panels.any { it.skeleton && it.altBitmap != null }
        if (hasSkeleton) {
            if (pulseAnimator == null) {
                pulseBright = true
                pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 520L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.RESTART
                    interpolator = LinearInterpolator()
                    addUpdateListener { anim ->
                        pulseBright = (anim.animatedValue as Float) < 0.5f
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulseBright = true
        }
    }

    override fun onDetachedFromWindow() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDetachedFromWindow()
    }

    fun overlayRects(): List<RectI> = panels.map { it.rectInt }

    fun hasAnySkeleton(): Boolean = panels.any { it.skeleton }

    fun holePoints(): IntArray = holeXY

    /**
     * 抓帧后探测：帧里若仍出现译文面板的底色，说明抓到了悬浮窗隐藏前合成的旧帧。
     * 用于流水线重试抓帧，避免把自家译文当原文识别（同语言跳过）。
     */
    fun frameShowsPanels(frame: Bitmap): Boolean {
        val ps = panels
        if (ps.isEmpty()) return false
        val fw = frame.width
        val fh = frame.height
        var total = 0
        var match = 0
        for (p in ps) {
            val pts = p.probePts
            val cols = p.probeColors
            var i = 0
            while (i + 1 < pts.size && (i / 2) < cols.size) {
                val x = pts[i]
                val y = pts[i + 1]
                val exp = cols[i / 2]
                i += 2
                if (x < 0 || y < 0 || x >= fw || y >= fh) continue
                total++
                val c = frame.getPixel(x, y)
                val dr = abs(((c shr 16) and 0xFF) - ((exp shr 16) and 0xFF))
                val dg = abs(((c shr 8) and 0xFF) - ((exp shr 8) and 0xFF))
                val db = abs((c and 0xFF) - (exp and 0xFF))
                if (dr <= 10 && dg <= 10 && db <= 10) match++
            }
        }
        return total >= 2 && match * 2 >= total
    }

    override fun onDraw(canvas: Canvas) {
        val bright = pulseBright
        for (b in panels) {
            val bmp = if (b.skeleton && !bright && b.altBitmap != null) b.altBitmap else b.bitmap
            canvas.drawBitmap(bmp, b.drawX, b.drawY, null)
        }
        if (holePts.isNotEmpty()) {
            canvas.drawPoints(holePts, clearPaint)
        }
    }
}