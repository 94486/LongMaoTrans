package com.longmaotrans.app.pipeline

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 漫画气泡检测（启发式，无额外模型）：
 * 在粗网格上用亮度“值通道”V=max(R,G,B) 同时检测
 *  - 亮底气泡（被深色描边/文字包围的亮色连通区）
 *  - 暗底气泡（被亮色描边/背景包围的暗色连通区，如反色/夜景/彩色条漫）
 * 阈值按整页网格亮度分布自适应（p80/p20），不再依赖固定 158/112；
 * 允许仅触碰画面单边的气泡（屏幕边缘截断的情况），仍排除触碰多边、整页大小的开放亮区/暗区。
 */
object BubbleDetector {
    data class Bubble(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val area: Float get() = width * height
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    fun detect(
        pixels: IntArray,
        w: Int,
        h: Int,
        maxFillFraction: Float = 0.25f,
        maxBoxFraction: Float = 0.30f
    ): List<Bubble> {
        if (w < 16 || h < 16) return emptyList()
        val f = max(2, ceil(max(w, h) / 360.0).toInt())
        val gw = w / f
        val gh = h / f
        if (gw < 8 || gh < 8) return emptyList()
        val n = gw * gh
        val minV = IntArray(n)
        val maxV = IntArray(n)
        val avgV = IntArray(n)
        for (gy in 0 until gh) {
            val y0 = gy * f
            val y1 = min(h, y0 + f)
            for (gx in 0 until gw) {
                val x0 = gx * f
                val x1 = min(w, x0 + f)
                var mn = 255
                var mx = 0
                var sum = 0L
                var cnt = 0
                for (y in y0 until y1) {
                    val row = y * w
                    for (x in x0 until x1) {
                        val p = pixels[row + x]
                        val r = (p shr 16) and 0xFF
                        val g = (p shr 8) and 0xFF
                        val b = p and 0xFF
                        val v = if (r >= g) (if (r >= b) r else b) else (if (g >= b) g else b)
                        if (v < mn) mn = v
                        if (v > mx) mx = v
                        sum += v
                        cnt++
                    }
                }
                val idx = gy * gw + gx
                minV[idx] = mn
                maxV[idx] = mx
                avgV[idx] = if (cnt > 0) (sum / cnt).toInt() else 0
            }
        }
        // 整页亮度分布 → 自适应阈值
        val sorted = avgV.copyOf()
        sorted.sort()
        val p20 = sorted[(n * 0.20).toInt().coerceIn(0, n - 1)]
        val p80 = sorted[(n * 0.80).toInt().coerceIn(0, n - 1)]
        val lightMin = (p80 * 0.56f).toInt().coerceIn(125, 160)
        val darkMax = (p20 * 1.40f).toInt().coerceIn(84, 120)

        val result = ArrayList<Bubble>()
        val visited = BooleanArray(n)
        val stack = IntArray(n)
        val interior = BooleanArray(n)

        fun collect(light: Boolean) {
            for (i in 0 until n) {
                interior[i] = if (light) minV[i] >= lightMin else maxV[i] <= darkMax
                visited[i] = false
            }
            val minCells = max(10, (n * 0.0008).toInt())
            val maxCount = (n * maxFillFraction).toInt()
            val maxBoxCells = (n.toLong() * maxBoxFraction).toDouble()
            for (start in 0 until n) {
                if (visited[start] || !interior[start]) continue
                var sp = 0
                stack[sp++] = start
                visited[start] = true
                var count = 0
                var minX = gw
                var minY = gh
                var maxX = -1
                var maxY = -1
                while (sp > 0) {
                    val idx = stack[--sp]
                    val x = idx % gw
                    val y = idx / gw
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    if (x > 0) {
                        val nb = idx - 1
                        if (!visited[nb] && interior[nb]) {
                            visited[nb] = true
                            stack[sp++] = nb
                        }
                    }
                    if (x < gw - 1) {
                        val nb = idx + 1
                        if (!visited[nb] && interior[nb]) {
                            visited[nb] = true
                            stack[sp++] = nb
                        }
                    }
                    if (y > 0) {
                        val nb = idx - gw
                        if (!visited[nb] && interior[nb]) {
                            visited[nb] = true
                            stack[sp++] = nb
                        }
                    }
                    if (y < gh - 1) {
                        val nb = idx + gw
                        if (!visited[nb] && interior[nb]) {
                            visited[nb] = true
                            stack[sp++] = nb
                        }
                    }
                }
                if (count < minCells) continue
                if (count > maxCount) continue
                // 触碰两条及以上画面边缘的是开放背景区域；仅触碰单边允许（屏幕边缘截断的气泡）
                var edges = 0
                if (minX <= 0) edges++
                if (minY <= 0) edges++
                if (maxX >= gw - 1) edges++
                if (maxY >= gh - 1) edges++
                if (edges >= 2) continue
                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < 6 || bh < 6) continue
                if (bw.toLong() * bh > maxBoxCells) continue
                val fill = count.toFloat() / (bw * bh)
                if (fill < 0.30f) continue
                val aspect = max(bw, bh).toFloat() / min(bw, bh)
                if (aspect > 8f) continue
                result.add(
                    Bubble(
                        left = (minX * f).toFloat(),
                        top = (minY * f).toFloat(),
                        right = min(w, (maxX + 1) * f).toFloat(),
                        bottom = min(h, (maxY + 1) * f).toFloat()
                    )
                )
            }
        }

        collect(light = true)
        collect(light = false)

        // 去重（两种极性理论上互斥，这里防御性合并高度重叠候选，保留面积更大者）
        result.sortByDescending { it.area }
        val kept = ArrayList<Bubble>(result.size)
        for (b in result) {
            val dup = kept.any { k ->
                val inter = max(0f, min(k.right, b.right) - max(k.left, b.left)) *
                    max(0f, min(k.bottom, b.bottom) - max(k.top, b.top))
                inter > min(k.area, b.area) * 0.70f
            }
            if (!dup) kept.add(b)
            if (kept.size >= 24) break
        }
        return kept
    }

    fun containsEllipse(b: Bubble, cx: Float, cy: Float, margin: Float = 0f): Boolean {
        val rx = b.width * 0.5f + margin
        val ry = b.height * 0.5f + margin
        if (rx <= 1f || ry <= 1f) return false
        val dx = (cx - b.centerX) / rx
        val dy = (cy - b.centerY) / ry
        return dx * dx + dy * dy <= 1.06f
    }

    fun overlapRatio(b: Bubble, left: Float, top: Float, right: Float, bottom: Float): Float {
        val l = max(b.left, left)
        val t = max(b.top, top)
        val rr = min(b.right, right)
        val bb = min(b.bottom, bottom)
        if (rr <= l || bb <= t) return 0f
        val inter = (rr - l) * (bb - t)
        val area = max(1f, (right - left) * (bottom - top))
        return inter / area
    }

    /** 文字行是否整体位于气泡内部（要求行框 ≥ [coverage] 的面积落在气泡框内）。 */
    fun containsTextBox(
        b: Bubble, left: Float, top: Float, right: Float, bottom: Float, coverage: Float = 0.85f
    ): Boolean = overlapRatio(b, left, top, right, bottom) >= coverage
}
