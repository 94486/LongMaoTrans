package com.longmaotrans.app.capture

import android.media.Image
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/** 纯 Kotlin 整数矩形（屏幕/选区坐标）。 */
data class RectI(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** 直接从 Image 的 RGBA 缓冲区采样探针点的亮度。 */
object ProbeSampler {
    fun sample(image: Image, probes: IntArray): IntArray {
        val n = probes.size / 2
        val out = IntArray(n) { -1 }
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val limit = buf.limit()
        for (i in 0 until n) {
            val x = probes[i * 2]
            val y = probes[i * 2 + 1]
            if (x < 0 || y < 0 || x >= w || y >= h) continue
            val idx = y * rowStride + x * pixelStride
            if (idx < 0 || idx + 2 >= limit) continue
            val r = buf.get(idx).toInt() and 0xFF
            val g = buf.get(idx + 1).toInt() and 0xFF
            val b = buf.get(idx + 2).toInt() and 0xFF
            out[i] = (r * 77 + g * 150 + b * 29) shr 8
        }
        return out
    }
}

object ProbePlanner {
    private const val MAX_GRID_PROBES = 18_000
    private const val MAX_HOLE_PROBES = 2_400

    /**
     * 构建探针点（x,y 交替 IntArray）：
     * 1) ROI 内均匀网格，跳过被译文字块覆盖的区域；
     * 2) 译文字块背景上的针孔点（1px 透明孔），用于检测被译文遮挡处的画面变化。
     */
    fun build(frameW: Int, frameH: Int, roi: RectI, overlayRects: List<RectI>, holes: IntArray): IntArray {
        val out = ArrayList<Int>(MAX_GRID_PROBES * 2 + MAX_HOLE_PROBES * 2)
        val rl = roi.left.coerceIn(0, frameW)
        val rt = roi.top.coerceIn(0, frameH)
        val rr = roi.right.coerceIn(0, frameW)
        val rb = roi.bottom.coerceIn(0, frameH)
        val rw = rr - rl
        val rh = rb - rt
        if (rw <= 0 || rh <= 0) return IntArray(0)
        val area = rw.toDouble() * rh
        val stride = max(8, ceil(sqrt(area / MAX_GRID_PROBES)).toInt())
        var y = rt + stride / 2
        while (y < rb) {
            var x = rl + stride / 2
            while (x < rr) {
                if (!insideAny(x, y, overlayRects)) {
                    out.add(x)
                    out.add(y)
                }
                x += stride
            }
            y += stride
        }
        val holeCount = holes.size / 2
        if (holeCount > 0) {
            val step = if (holeCount > MAX_HOLE_PROBES) ceil(holeCount.toDouble() / MAX_HOLE_PROBES).toInt() else 1
            var i = 0
            while (i < holeCount) {
                val x = holes[i * 2]
                val y = holes[i * 2 + 1]
                if (x in 0 until frameW && y in 0 until frameH) {
                    out.add(x)
                    out.add(y)
                }
                i += step
            }
        }
        return out.toIntArray()
    }

    private fun insideAny(x: Int, y: Int, rects: List<RectI>): Boolean {
        for (r in rects) {
            if (x >= r.left - 2 && x <= r.right + 2 && y >= r.top - 2 && y <= r.bottom + 2) return true
        }
        return false
    }

    fun changedCount(a: IntArray, b: IntArray, threshold: Int = 26): Int {
        if (a.size != b.size) return Int.MAX_VALUE
        var count = 0
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            if (x < 0 || y < 0) continue
            if (abs(x - y) > threshold) count++
        }
        return count
    }

    /** 只统计尾部 [from] 之后的探针变化（译文面板上的针孔点）。 */
    fun changedCountRange(a: IntArray, b: IntArray, from: Int, threshold: Int = 26): Int {
        if (a.size != b.size) return Int.MAX_VALUE
        val start = from.coerceIn(0, a.size)
        var count = 0
        for (i in start until a.size) {
            val x = a[i]
            val y = b[i]
            if (x < 0 || y < 0) continue
            if (abs(x - y) > threshold) count++
        }
        return count
    }

    /** 与 [build] 追加的针孔探针数量一致，用于区分网格探针与面板遮挡下的针孔探针。 */
    fun holeProbeCount(holeXYSize: Int): Int {
        val holeCount = holeXYSize / 2
        if (holeCount <= 0) return 0
        val step = if (holeCount > MAX_HOLE_PROBES) ceil(holeCount.toDouble() / MAX_HOLE_PROBES).toInt() else 1
        return (holeCount + step - 1) / step
    }

    fun changedFraction(a: IntArray, b: IntArray, threshold: Int = 26): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        return changedCount(a, b, threshold).toFloat() / a.size
    }
}
