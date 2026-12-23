package com.longmaotrans.app

import com.longmaotrans.app.overlay.OverlayText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayTextTest {
    /** 固定字宽：CJK/全角 2，其他 1（空格为 1）。 */
    private fun mono(s: String): Float {
        var w = 0f
        for (ch in s) w += if (ch.code > 0xFF) 2f else 1f
        return w
    }

    @Test
    fun balancedWrapAvoidsOneCharWidow() {
        // 15 个等宽字，按 7 字宽贪心会得到 7/7/1，均衡后应为 5/5/5
        val text = "一二三四五六七八九十甲乙丙丁戊"
        val out = OverlayText.wrapBalanced(text, 14f) { mono(it) }
        val lines = out.split("\n")
        assertEquals(3, lines.size)
        assertTrue("lines=$lines", lines.all { it.length == 5 })
        assertEquals(text, out.replace("\n", ""))
    }

    @Test
    fun closingPunctuationSticksToPreviousToken() {
        val text = "一二三四五，六七八九十。"
        val out = OverlayText.wrapBalanced(text, 12f) { mono(it) }
        val lines = out.split("\n")
        assertEquals(2, lines.size)
        assertFalse(lines[1].startsWith("，"))
        assertFalse(lines[1].startsWith("。"))
        assertEquals(text, out.replace("\n", ""))
    }

    @Test
    fun quoteTextKeepsBracketsAndClosingPunctuationOffBadEdges() {
        val text = "他说「你好。」然后走了"
        val out = OverlayText.wrapBalanced(text, 10f) { mono(it) }
        val lines = out.split("\n")
        assertTrue(lines.size >= 2)
        for (line in lines) {
            assertFalse("starts with closing: $line", OverlayText.isClosingPunct(line[0]))
            assertFalse("ends with opening: $line", OverlayText.isOpeningPunct(line.last()))
        }
        assertEquals(text, out.replace("\n", ""))
    }

    @Test
    fun oversizedSingleTokenIsLeftUnwrapped() {
        val text = "abcdefghij"
        assertEquals(text, OverlayText.wrapBalanced(text, 4f) { mono(it) })
        // 含禁则粘合后超过行宽的单 token 也不强行拆开
        val punct = "你好，世界"
        assertEquals(punct, OverlayText.wrapBalanced(punct, 3f) { mono(it) })
    }

    @Test
    fun englishWordsBalanceWithoutBreakingWords() {
        val text = "hello world foo bar"
        val out = OverlayText.wrapBalanced(text, 10f) { mono(it) }
        val lines = out.split("\n")
        assertEquals(listOf("hello", "world", "foo bar"), lines)
        assertEquals(text, lines.joinToString(" "))
    }

    @Test
    fun explicitNewlinesArePreservedPerParagraph() {
        val text = "第一段\n第二段很长"
        val out = OverlayText.wrapBalanced(text, 8f) { mono(it) }
        assertEquals(listOf("第一段", "第二段", "很长"), out.split("\n"))
    }

    @Test
    fun singleLineTextUnchanged() {
        assertEquals("你好", OverlayText.wrapBalanced("你好", 20f) { mono(it) })
    }
}