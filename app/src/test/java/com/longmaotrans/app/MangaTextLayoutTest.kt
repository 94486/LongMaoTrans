package com.longmaotrans.app

import com.longmaotrans.app.overlay.MangaTextLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTextLayoutTest {
    @Test
    fun tokenizeKeepsLatinRunsAndRotatesVerticalSpecials() {
        val tokens = MangaTextLayout.tokenize("你好ABC123、世界…ー")
        val texts = tokens.map { it.text }
        assertEquals(listOf("你", "好", "ABC123", "、", "世", "界", "…", "ー"), texts)
        assertTrue(tokens.first { it.text == "ABC123" }.rotated)
        assertTrue(tokens.first { it.text == "…" }.rotated)
        assertTrue(tokens.first { it.text == "…" }.closing)
        assertTrue(tokens.first { it.text == "ー" }.rotated)
        assertTrue(tokens.first { it.text == "、" }.closing)
        assertFalse(tokens.first { it.text == "你" }.rotated)
    }

    @Test
    fun closingPunctuationIsPulledWithPreviousToken() {
        val tokens = MangaTextLayout.tokenize("你好。")
        val weights = IntArray(tokens.size) { 1 }
        // 容量 2：朴素分列 [你,好],[。]，禁则修正为 [你],[好。]
        val cols = MangaTextLayout.splitColumns(tokens, weights, maxWeight = 2, maxCols = 2)
        assertNotNull(cols)
        assertEquals(2, cols!!.size)
        assertEquals(1, cols[0].weight)
        assertEquals(2, cols[1].weight)
        assertEquals("好", tokens[cols[1].start].text)
        assertEquals("。", tokens[cols[1].endExclusive - 1].text)
    }

    @Test
    fun openingPunctuationIsPushedToNextColumn() {
        val tokens = MangaTextLayout.tokenize("你「好")
        val weights = IntArray(tokens.size) { 1 }
        val cols = MangaTextLayout.splitColumns(tokens, weights, maxWeight = 2, maxCols = 2)
        assertNotNull(cols)
        assertEquals(2, cols!!.size)
        // 开标点「不能留在第一列末尾
        assertEquals("「", tokens[cols[1].start].text)
    }

    @Test
    fun balancedSplitKeepsColumnsEven() {
        val tokens = MangaTextLayout.tokenize("一二三四五六七八九十")
        val weights = IntArray(tokens.size) { 1 }
        val cols = MangaTextLayout.splitBalanced(tokens, weights, maxWeight = 6, maxCols = 3)
        assertNotNull(cols)
        assertEquals(2, cols!!.size)
        assertEquals(5, cols[0].weight)
        assertEquals(5, cols[1].weight)
    }

    @Test
    fun bracketsRotateAndBindAsKinsokuClusters() {
        val tokens = MangaTextLayout.tokenize("「你好」")
        assertEquals(4, tokens.size)
        val open = tokens[0]
        assertEquals("「", open.text)
        assertTrue(open.rotated)
        assertTrue(open.opening)
        val close = tokens[3]
        assertEquals("」", close.text)
        assertTrue(close.rotated)
        assertTrue(close.closing)
        // 容量 2：「绑定后一字，」绑定前一字，可以在“你/好”之间换列，但不会把括号留在列首/列尾
        val weights = IntArray(tokens.size) { 1 }
        val cols = MangaTextLayout.splitColumns(tokens, weights, maxWeight = 2, maxCols = 3)
        assertNotNull(cols)
        assertEquals(2, cols!!.size)
        assertEquals(0, cols[0].start)
        assertEquals(2, cols[0].endExclusive)
        assertEquals(2, cols[1].start)
        assertEquals(4, cols[1].endExclusive)
    }

    @Test
    fun rotatedTokenConsumesWeightAndRejectsOversizeColumn() {
        val tokens = MangaTextLayout.tokenize("A")
        val weights = intArrayOf(1)
        assertTrue(MangaTextLayout.splitColumns(tokens, weights, 1, 1) != null)
        val heavy = intArrayOf(4)
        assertEquals(null, MangaTextLayout.splitColumns(tokens, heavy, maxWeight = 3, maxCols = 2))
    }
}
