package com.longmaotrans.app.overlay

import kotlin.math.ceil

/**
 * 漫画竖排排版规则（纯逻辑，可 JVM 单测）：
 *  - 分词：英文/数字连续串作为整体横转 90°；长音「ー」、省略号「…‥」等旋转；
 *  - 禁则：闭标点（。、」等）不置列首，开标点（「（等）不置列尾；
 *  - 分列：先按最大容量分列，再尝试按平均容量重新分列以均衡各列高度。
 */
object MangaTextLayout {
    data class Token(
        val text: String,
        val rotated: Boolean,
        val closing: Boolean = false,
        val opening: Boolean = false
    )

    data class Column(val start: Int, val endExclusive: Int, val weight: Int)

    private const val CLOSING = "。、，．,.！？!?：:；;）)」』】〕〉》”’"
    private const val OPENING = "（(「『【〔〈《“‘"
    private const val ROTATED_SINGLE = "ー—―…‥～~"
    private const val ROTATED_BRACKETS = "（）()「」『』【】〔〕〈〉《》[]［］"

    private fun isAsciiWordChar(c: Char): Boolean =
        (c.code < 128 && c.isLetterOrDigit()) || c in "%+-#/&@._$'"

    fun tokenize(text: String): List<Token> {
        val out = ArrayList<Token>(text.length)
        val sb = StringBuilder()
        fun flush() {
            if (sb.isNotEmpty()) {
                out.add(Token(sb.toString(), rotated = true))
                sb.setLength(0)
            }
        }
        for (ch in text) {
            if (ch.isWhitespace()) {
                flush()
                continue
            }
            if (isAsciiWordChar(ch)) {
                sb.append(ch)
                continue
            }
            flush()
            val s = ch.toString()
            val closing = ch in CLOSING
            val opening = ch in OPENING
            when {
                ch in ROTATED_SINGLE -> out.add(
                    Token(s, rotated = true, closing = ch == 'ー' || ch == '…' || ch == '‥')
                )
                // 括号在竖排中旋转 90° 呈现，同时保留开/闭属性用于禁则绑定
                ch in ROTATED_BRACKETS -> out.add(Token(s, rotated = true, closing = closing, opening = opening))
                closing -> out.add(Token(s, rotated = false, closing = true))
                opening -> out.add(Token(s, rotated = false, opening = true))
                else -> out.add(Token(s, rotated = false))
            }
        }
        flush()
        return out
    }

    /**
     * 按权重（占用的行数）把 token 切成若干列（返回顺序即阅读顺序：第 0 列在最右侧）。
     * 先构建“禁则簇”：开标点与后一个 token 绑定、闭标点与前一个 token 绑定，分列只在簇间进行，
     * 从而保证闭标点不置列首、开标点不置列尾；每列权重不超过 [maxWeight]，列数不超过 [maxCols]。
     */
    fun splitColumns(tokens: List<Token>, weights: IntArray, maxWeight: Int, maxCols: Int): List<Column>? {
        val n = tokens.size
        if (n == 0) return emptyList()
        if (maxWeight < 1 || maxCols < 1 || weights.size != n) return null
        // 1) 构建禁则簇（token 索引区间与总权重）
        val clusterStarts = ArrayList<Int>()
        val clusterEnds = ArrayList<Int>()
        val clusterWeights = ArrayList<Int>()
        var i = 0
        while (i < n) {
            val start = i
            var j = i
            while (j < n && tokens[j].opening) j++
            if (j < n) {
                j++ // 基础 token（可以是普通字/旋转词/孤立闭标点）
                while (j < n && tokens[j].closing) j++
            }
            var w = 0
            for (k in start until j) w += weights[k].coerceAtLeast(1)
            if (w > maxWeight) return null
            clusterStarts.add(start)
            clusterEnds.add(j)
            clusterWeights.add(w)
            i = j
        }
        // 2) 按簇贪婪分列
        val bounds = ArrayList<Int>()
        bounds.add(0)
        var curW = 0
        var ci = 0
        while (ci < clusterStarts.size) {
            val cw = clusterWeights[ci]
            if (curW > 0 && curW + cw > maxWeight) {
                bounds.add(clusterEnds[ci - 1])
                curW = 0
            }
            curW += cw
            ci++
        }
        bounds.add(n)
        if (bounds.size - 1 > maxCols) return null
        val colsOut = ArrayList<Column>(bounds.size - 1)
        for (c in 0 until bounds.size - 1) {
            val s = bounds[c]
            val e = bounds[c + 1]
            var w = 0
            for (k in s until e) w += weights[k].coerceAtLeast(1)
            colsOut.add(Column(s, e, w))
        }
        return colsOut
    }

    /**
     * 均衡分列：先按最大容量分列；若得到多列，再以平均每列容量尝试重新分列，
     * 使各列高度更均匀（失败则回退首次结果）。
     */
    fun splitBalanced(tokens: List<Token>, weights: IntArray, maxWeight: Int, maxCols: Int): List<Column>? {
        val base = splitColumns(tokens, weights, maxWeight, maxCols) ?: return null
        if (base.size <= 1) return base
        val total = weights.sumOf { it.coerceAtLeast(1) }
        val target = ceil(total.toDouble() / base.size).toInt().coerceAtLeast(1)
        if (target >= maxWeight) return base
        val balanced = splitColumns(tokens, weights, target, maxCols)
        return if (balanced != null && balanced.size <= maxCols) balanced else base
    }
}
