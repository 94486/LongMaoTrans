package com.longmaotrans.app.overlay

import java.text.BreakIterator

/** 译文排版用到的纯文本工具（可 JVM 单测）。 */
object OverlayText {
    /** 行首禁则：这些标点不能出现在新行开头，需粘在前一个词/字上。 */
    private const val CLOSING = "，。、；：！？）］｝」』】〉》”’…—～·,.!?;:)]}%％‰℃°"

    /** 行尾禁则：这些标点不能留在行尾，需粘在后一个词/字上。 */
    private const val OPENING = "（［｛「『【〈《“‘([{￥$¥"

    /** 小假名/长音等：日文排版里不宜出现在行首或列首的字符，同样粘到前一个字符。 */
    private const val SMALL_KANA = "っゃゅょぁぃぅぇぉゎッャュョァィゥェォヮー"

    fun isClosingPunct(ch: Char): Boolean = CLOSING.indexOf(ch) >= 0
    fun isOpeningPunct(ch: Char): Boolean = OPENING.indexOf(ch) >= 0

    private data class Tok(val text: String, val width: Float)

    private fun isCjk(code: Int): Boolean =
        code in 0x3040..0x30FF || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF ||
            code in 0xF900..0xFAFF || code in 0xAC00..0xD7AF

    private fun isWordChar(ch: Char): Boolean =
        ch.isLetterOrDigit() && !isCjk(ch.code) && ch.code < 0x2E80

    /**
     * 逐段切分为不可再拆的词/字（含禁则粘合）：
     *  - CJK 每字一个 token；行首禁则标点、小假名粘到前一个 token；
     *  - 行尾禁则标点作为“前缀”粘到后一个 token；
     *  - 西文按单词（保留词内连字符/撇号/小数点）切分，词间空格单独记录为间隔。
     */
    private fun tokenizeParagraph(p: String, widthOf: (String) -> Float): List<Tok> {
        val out = ArrayList<Tok>()
        var openPrefix = StringBuilder()
        var spacePending = false
        var i = 0
        fun push(text: String) {
            val full = if (openPrefix.isNotEmpty()) openPrefix.toString() + text else text
            openPrefix = StringBuilder()
            if (full.isNotEmpty()) out.add(Tok(full, widthOf(full)))
        }
        while (i < p.length) {
            val ch = p[i]
            if (ch.isWhitespace()) {
                spacePending = true
                i++
                continue
            }
            if (spacePending) {
                if (out.isNotEmpty()) out.add(Tok(" ", widthOf(" ")))
                spacePending = false
            }
            // 行尾禁则：先记作前缀，粘到下一个 token
            if (isOpeningPunct(ch)) {
                openPrefix.append(ch)
                i++
                continue
            }
            // 行首禁则 / 小假名：粘到前一个非空格 token
            if (isClosingPunct(ch) || SMALL_KANA.indexOf(ch) >= 0) {
                val last = out.lastOrNull()
                if (last != null && last.text != " ") {
                    val merged = last.text + ch
                    out[out.size - 1] = Tok(merged, widthOf(merged))
                } else {
                    push(ch.toString())
                }
                i++
                continue
            }
            if (isCjk(ch.code)) {
                push(ch.toString())
                i++
                continue
            }
            if (ch.isHighSurrogate() && i + 1 < p.length && p[i + 1].isLowSurrogate()) {
                push(p.substring(i, i + 2))
                i += 2
                continue
            }
            if (isWordChar(ch)) {
                val sb = StringBuilder()
                sb.append(ch)
                i++
                while (i < p.length) {
                    val c = p[i]
                    if (isWordChar(c)) {
                        sb.append(c)
                        i++
                    } else if ((c == '\'' || c == '’' || c == '-' || c == '.') && i + 1 < p.length &&
                        isWordChar(p[i + 1]) && (c != '.' || (sb.isNotEmpty() && sb.last().isDigit() && p[i + 1].isDigit()))
                    ) {
                        sb.append(c)
                        i++
                    } else break
                }
                push(sb.toString())
                continue
            }
            // 其余符号单独成 token
            push(ch.toString())
            i++
        }
        if (openPrefix.isNotEmpty()) push("")
        // 清理行首/行尾多余空格 token
        while (out.isNotEmpty() && out.last().text == " ") out.removeAt(out.size - 1)
        return out
    }

    /** 贪心按 [width] 折行，遵守禁则（token 已粘合），不在行首/行尾留空格。 */
    private fun greedy(tokens: List<Tok>, width: Float, spaceW: Float): List<String> {
        val lines = ArrayList<String>()
        val cur = StringBuilder()
        var curW = 0f
        for (tk in tokens) {
            if (tk.text == " ") {
                if (cur.isNotEmpty()) {
                    cur.append(' ')
                    curW += spaceW
                }
                continue
            }
            if (cur.isNotEmpty() && curW + tk.width > width + 0.01f) {
                val line = cur.toString().trimEnd()
                if (line.isNotEmpty()) lines.add(line)
                cur.setLength(0)
                cur.append(tk.text)
                curW = tk.width
            } else {
                cur.append(tk.text)
                curW += tk.width
            }
        }
        val last = cur.toString().trimEnd()
        if (last.isNotEmpty()) lines.add(last)
        return lines
    }

    /**
     * 均衡折行（中文排版“避孤字/末行过短”）：在不超过原贪心折行数的前提下，
     * 二分寻找最小行宽，使各行宽度尽量接近，且遵守行首/行尾禁则。
     *
     * @param maxWidth 可用行宽（像素）
     * @param measure 字符串宽度测量（如 `TextPaint.measureText`）
     * @return 用 '\n' 显式断行后的文本；若存在单个不可断片段宽于 [maxWidth] 或仅一行则原样返回。
     */
    fun wrapBalanced(text: String, maxWidth: Float, measure: (String) -> Float): String {
        if (text.isEmpty() || maxWidth <= 0f) return text
        val spaceW = measure(" ")
        val paragraphs = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val outParas = ArrayList<String>(paragraphs.size)
        var changed = false
        for (raw in paragraphs) {
            val para = raw.trim()
            if (para.isEmpty()) {
                outParas.add("")
                continue
            }
            val tokens = tokenizeParagraph(para, measure)
            if (tokens.isEmpty()) {
                outParas.add("")
                continue
            }
            val maxTokW = tokens.maxOfOrNull { it.width } ?: 0f
            if (maxTokW > maxWidth + 0.01f) {
                outParas.add(para)
                continue
            }
            val greedyLines = greedy(tokens, maxWidth, spaceW)
            if (greedyLines.size <= 1) {
                outParas.add(para)
                continue
            }
            val targetCount = greedyLines.size
            var lo = maxTokW
            var hi = maxWidth
            var guard = 0
            while (hi - lo > 0.5f && guard < 20) {
                val mid = (lo + hi) * 0.5f
                if (greedy(tokens, mid, spaceW).size <= targetCount) hi = mid else lo = mid
                guard++
            }
            val balanced = greedy(tokens, hi, spaceW)
            val result = if (balanced.size <= targetCount && balanced.isNotEmpty()) balanced.joinToString("\n") else greedyLines.joinToString("\n")
            if (result != para) changed = true
            outParas.add(result)
        }
        return if (!changed) text else outParas.joinToString("\n")
    }

    /**
     * 按 [BreakIterator] 的行断规则切出“不可跨行拆分的片段”：西文按单词、CJK 按单字、
     * 泰文按词典段。用于限制最大字号，避免竖向空间富余时把英文长词从中间折断。
     */
    fun unbreakableRuns(text: String): List<String> {
        val t = text.trim()
        if (t.isEmpty()) return emptyList()
        return try {
            val iter = BreakIterator.getLineInstance()
            iter.setText(t)
            val out = ArrayList<String>()
            var s = iter.first()
            var e = iter.next()
            while (e != BreakIterator.DONE) {
                val run = t.substring(s, e).trimEnd()
                if (run.isNotEmpty()) out.add(run)
                s = e
                e = iter.next()
            }
            if (out.isEmpty()) listOf(t) else out
        } catch (_: Throwable) {
            listOf(t)
        }
    }
}