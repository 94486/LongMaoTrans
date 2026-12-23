package com.longmaotrans.app.overlay

import kotlin.math.max
import kotlin.math.min

/** 纯 Kotlin 浮点矩形（不依赖 Android，便于 JVM 单测）。 */
data class FRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val cx: Float get() = (left + right) * 0.5f
    val cy: Float get() = (top + bottom) * 0.5f

    fun overlapsY(o: FRect, gap: Float): Boolean =
        o.bottom > top - gap && o.top < bottom + gap

    fun overlapsX(o: FRect, gap: Float): Boolean =
        o.right > left - gap && o.left < right + gap
}

/**
 * 原位译文块几何解析（纯逻辑，可 JVM 单测）。
 *
 * 参考 PlayTranslate 的 OverlayLayout 思路：
 *  - 每个原文块拥有一个“可放置区域” [Slot.bounds]：以原文为中心，只向空白处扩展；
 *  - 避让所有其他原文块（不能盖住别的待译/原文文字）与已放置的译文面板；
 *  - 按阅读顺序依次处理，先放置者优先占用空白，从而保证译文面板互不重叠；
 *  - 对齐方式跟随原文（多行左/中/右），竖排与单行默认居中。
 */
object OverlayLayout {
    enum class Align { LEFT, CENTER, RIGHT }

    data class Block(
        val src: FRect,
        val lineRects: List<FRect> = emptyList(),
        val vertical: Boolean = false,
        val bubble: Boolean = false
    )

    data class Slot(
        /** 面板允许占用的区域（一定完整包含原文块 src，且已避开其他块与已放置面板）。 */
        val bounds: FRect,
        /** 期望宽度（含内边距）：原文宽 + 两侧内边距，或不小于调用方给出的最小宽度，受 bounds 限制。 */
        val prefW: Float,
        val anchorCx: Float,
        val anchorCy: Float,
        val align: Align
    )

    fun inferAlign(lineRects: List<FRect>, vertical: Boolean): Align {
        if (vertical || lineRects.size <= 1) return Align.CENTER
        var minL = Float.MAX_VALUE
        var maxL = -Float.MAX_VALUE
        var minR = Float.MAX_VALUE
        var maxR = -Float.MAX_VALUE
        var minC = Float.MAX_VALUE
        var maxC = -Float.MAX_VALUE
        for (r in lineRects) {
            if (r.width <= 1f || r.height <= 1f) continue
            minL = min(minL, r.left); maxL = max(maxL, r.left)
            minR = min(minR, r.right); maxR = max(maxR, r.right)
            minC = min(minC, r.cx); maxC = max(maxC, r.cx)
        }
        if (minL == Float.MAX_VALUE) return Align.CENTER
        val leftSpread = maxL - minL
        val rightSpread = maxR - minR
        val centerSpread = maxC - minC
        val best = min(leftSpread, min(rightSpread, centerSpread))
        return when {
            centerSpread <= best + 0.5f -> Align.CENTER
            leftSpread <= best + 0.5f -> Align.LEFT
            else -> Align.RIGHT
        }
    }

    fun resolve(
        blocks: List<Block>,
        viewW: Float,
        viewH: Float,
        margin: Float,
        padX: Float,
        padY: Float,
        gap: Float = 2f,
        minWidth: (Int) -> Float = { 0f }
    ): List<Slot> {
        val n = blocks.size
        val out = ArrayList<Slot>(n)
        // 所有原文块先作为障碍（保护还没轮到/尚未翻译的文字不被盖住）
        val obstacles = ArrayList<FRect>(n * 2)
        for (b in blocks) obstacles.add(b.src)
        val leftBound = margin
        val rightBound = viewW - margin
        val topBound = margin
        val bottomBound = viewH - margin

        for (i in 0 until n) {
            val b = blocks[i]
            val src = b.src
            val cx = src.cx
            val cy = src.cy

            // 1) 水平自由区间：只被与原文竖向带相交的障碍限制
            var freeL = leftBound
            var freeR = rightBound
            for (obs in obstacles) {
                if (obs === src) continue
                if (!obs.overlapsY(src, gap)) continue
                if (obs.right <= cx + 0.01f) {
                    if (obs.right + gap > freeL) freeL = obs.right + gap
                } else if (obs.left >= cx - 0.01f) {
                    if (obs.left - gap < freeR) freeR = obs.left - gap
                }
            }
            // 必须完整包含原文块
            if (freeL > src.left) freeL = src.left
            if (freeR < src.right) freeR = src.right
            if (freeR - freeL < src.width) {
                freeL = max(leftBound, src.left)
                freeR = min(rightBound, src.right)
            }

            val maxW = max(src.width, freeR - freeL)
            val wantW = max(src.width + 2f * padX, max(src.width, minWidth(i))).coerceAtLeast(src.width)
            val prefW = min(wantW, maxW)
            var left = cx - prefW * 0.5f
            left = left.coerceIn(freeL, max(freeL, freeR - prefW))
            val right = left + prefW

            // 2) 竖向自由区间：在面板水平范围内，被上下障碍限制
            var freeT = topBound
            var freeB = bottomBound
            for (obs in obstacles) {
                if (obs === src) continue
                if (!obs.overlapsX(FRect(left, 0f, right, 0f), gap)) continue
                if (obs.bottom <= cy + 0.01f) {
                    if (obs.bottom + gap > freeT) freeT = obs.bottom + gap
                } else if (obs.top >= cy - 0.01f) {
                    if (obs.top - gap < freeB) freeB = obs.top - gap
                }
            }
            if (freeT > src.top) freeT = src.top
            if (freeB < src.bottom) freeB = src.bottom
            if (freeB - freeT < src.height) {
                freeT = min(freeT, src.top)
                freeB = max(freeB, src.bottom)
            }

            val bounds = FRect(freeL, freeT, freeR, freeB)
            out.add(
                Slot(
                    bounds = bounds,
                    prefW = prefW,
                    anchorCx = cx,
                    anchorCy = cy,
                    align = inferAlign(b.lineRects, b.vertical)
                )
            )

            // 3) 预留本块在 [bounds.top, bounds.bottom] 内的整条竖向空间：
            //    实际面板高度要到排版后才知道（多行译文可能比原文高），把整段可放置区间
            //    先占住可保证后续块无论前一块最终多高都不会与它重叠。
            //    bounds 的上下界本来就由相邻原文块夹出，不会误占远处空白。
            obstacles.add(FRect(left, freeT, right, freeB))
        }
        return out
    }
}