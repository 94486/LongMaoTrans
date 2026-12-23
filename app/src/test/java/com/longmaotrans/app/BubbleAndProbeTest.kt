package com.longmaotrans.app

import com.longmaotrans.app.capture.ProbePlanner
import com.longmaotrans.app.capture.RectI
import com.longmaotrans.app.pipeline.BubbleDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleAndProbeTest {
    private fun page(w: Int, h: Int, bg: Int = 0xFFFFFFFF.toInt()): IntArray = IntArray(w * h) { bg }

    private fun fillRect(px: IntArray, w: Int, l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) {
            for (x in l until r) {
                px[y * w + x] = color
            }
        }
    }

    private fun drawOutlineBubble(px: IntArray, w: Int, color: Int) {
        fillRect(px, w, 100, 100, 300, 108, color)
        fillRect(px, w, 100, 252, 300, 260, color)
        fillRect(px, w, 100, 100, 108, 260, color)
        fillRect(px, w, 292, 100, 300, 260, color)
    }

    // ---------------- 气泡检测 ----------------

    @Test
    fun bubbleInsideDarkOutlineIsDetected() {
        val w = 400
        val h = 400
        val px = page(w, h)
        drawOutlineBubble(px, w, 0xFF000000.toInt())
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue("expected bubble detected", bubbles.isNotEmpty())
        val b = bubbles.firstOrNull { BubbleDetector.containsEllipse(it, 200f, 180f) }
        assertTrue("bubble should contain center", b != null)
        assertTrue(b!!.left in 100f..112f)
        assertTrue(b.right in 288f..300f)
        assertTrue(b.top in 100f..112f)
        assertTrue(b.bottom in 248f..260f)
    }

    @Test
    fun lightPageWithoutEnclosedRegionHasNoBubble() {
        val px = page(400, 400)
        assertTrue(BubbleDetector.detect(px, 400, 400).isEmpty())
    }

    @Test
    fun largeWhitePageInsideDarkFrameIsNotBubble() {
        val w = 600
        val h = 600
        val px = page(w, h, 0xFF000000.toInt())
        fillRect(px, w, 30, 30, 570, 570, 0xFFFFFFFF.toInt())
        assertTrue("open page background must not be a bubble", BubbleDetector.detect(px, w, h).isEmpty())
    }

    @Test
    fun whiteAreaTouchingScreenEdgeIsNotBubble() {
        val w = 600
        val h = 400
        val px = page(w, h, 0xFF000000.toInt())
        fillRect(px, w, 80, 0, 520, 400, 0xFFFFFFFF.toInt())
        assertTrue(BubbleDetector.detect(px, w, h).isEmpty())
    }

    @Test
    fun bubbleContainsTextBoxNeedsMostlyInside() {
        val b = BubbleDetector.Bubble(100f, 100f, 200f, 200f)
        assertTrue(BubbleDetector.containsTextBox(b, 110f, 110f, 190f, 190f))
        assertFalse(BubbleDetector.containsTextBox(b, 150f, 110f, 260f, 190f))
    }

    @Test
    fun darkBubbleOnDarkPageIsDetected() {
        val w = 400
        val h = 400
        val px = page(w, h, 0xFF08080C.toInt())
        // 白描边 + 深色内部的暗气泡
        val white = 0xFFFFFFFF.toInt()
        fillRect(px, w, 100, 100, 300, 108, white)
        fillRect(px, w, 100, 252, 300, 260, white)
        fillRect(px, w, 100, 100, 108, 260, white)
        fillRect(px, w, 292, 100, 300, 260, white)
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue("dark bubble should be detected", bubbles.any { BubbleDetector.containsEllipse(it, 200f, 180f) })
    }

    @Test
    fun coloredBubbleIsDetected() {
        val w = 400
        val h = 400
        val px = page(w, h, 0xFFFFFFFF.toInt())
        // 深色描边 + 蓝色内部（亮度值高、色调偏蓝）
        fillRect(px, w, 120, 120, 280, 240, 0xFF101010.toInt())
        fillRect(px, w, 128, 128, 272, 232, 0xFF6FA8FF.toInt())
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue("colored bubble should be detected", bubbles.any { BubbleDetector.containsEllipse(it, 200f, 180f) })
    }

    @Test
    fun bubbleTouchingBottomEdgeIsDetected() {
        val w = 600
        val h = 600
        val px = page(w, h, 0xFFFFFFFF.toInt())
        val black = 0xFF000000.toInt()
        // 气泡框 [150,350]-[450,600]，底边被屏幕截断（无底部描边）
        fillRect(px, w, 150, 350, 450, 358, black)
        fillRect(px, w, 150, 350, 158, 600, black)
        fillRect(px, w, 442, 350, 450, 600, black)
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue(
            "edge-clipped bubble should be detected",
            bubbles.any { it.bottom >= 598f && it.top in 344f..366f && it.left in 144f..166f }
        )
    }

    @Test
    fun darkPageHasNoBubble() {
        val px = page(300, 300, 0xFF101010.toInt())
        assertTrue(BubbleDetector.detect(px, 300, 300).isEmpty())
    }

    @Test
    fun tintedPageBubbleIsDetected() {
        val w = 400
        val h = 400
        val px = page(w, h, 0xFFE8E2D6.toInt())
        drawOutlineBubble(px, w, 0xFF222222.toInt())
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue(bubbles.isNotEmpty())
        assertTrue(bubbles.any { BubbleDetector.containsEllipse(it, 200f, 180f) })
    }

    @Test
    fun twoSeparateBubblesBothDetected() {
        val w = 500
        val h = 500
        val px = page(w, h)
        val black = 0xFF000000.toInt()
        // bubble A: [60,60]-[200,180]
        fillRect(px, w, 60, 60, 200, 68, black)
        fillRect(px, w, 60, 172, 200, 180, black)
        fillRect(px, w, 60, 60, 68, 180, black)
        fillRect(px, w, 192, 60, 200, 180, black)
        // bubble B: [280,260]-[440,400]
        fillRect(px, w, 280, 260, 440, 268, black)
        fillRect(px, w, 280, 392, 440, 400, black)
        fillRect(px, w, 280, 260, 288, 400, black)
        fillRect(px, w, 432, 260, 440, 400, black)
        val bubbles = BubbleDetector.detect(px, w, h)
        assertTrue(bubbles.any { BubbleDetector.containsEllipse(it, 130f, 120f) })
        assertTrue(bubbles.any { BubbleDetector.containsEllipse(it, 360f, 330f) })
    }

    // ---------------- 自动模式探针 ----------------

    @Test
    fun probesStayInsideRoiAndSkipOverlayRects() {
        val roi = RectI(100, 200, 300, 400)
        val probesNoOverlay = ProbePlanner.build(1000, 1000, roi, emptyList(), IntArray(0))
        assertTrue(probesNoOverlay.isNotEmpty())
        var i = 0
        while (i < probesNoOverlay.size) {
            val x = probesNoOverlay[i]
            val y = probesNoOverlay[i + 1]
            assertTrue(x in 100 until 300 && y in 200 until 400)
            i += 2
        }
        val overlay = listOf(RectI(100, 200, 300, 300))
        val probes = ProbePlanner.build(1000, 1000, roi, overlay, IntArray(0))
        assertTrue(probes.isNotEmpty())
        assertTrue("should have fewer grid probes when overlay covers top half", probes.size < probesNoOverlay.size)
        i = 0
        while (i < probes.size) {
            val x = probes[i]
            val y = probes[i + 1]
            assertFalse("probe $x,$y inside overlay", x in 98..302 && y in 198..302)
            i += 2
        }
    }

    @Test
    fun holesAreAppendedAsProbes() {
        val roi = RectI(0, 0, 100, 100)
        val holes = intArrayOf(50, 60, 10, 20, 500, 500)
        val probes = ProbePlanner.build(200, 200, roi, emptyList(), holes)
        val pairs = probes.toList().chunked(2).map { it[0] to it[1] }
        assertTrue(pairs.contains(50 to 60))
        assertTrue(pairs.contains(10 to 20))
        assertFalse(pairs.contains(500 to 500))
    }

    @Test
    fun emptyRoiProducesNoProbes() {
        assertEquals(0, ProbePlanner.build(200, 200, RectI(50, 50, 50, 80), emptyList(), IntArray(0)).size)
    }

    @Test
    fun changedCountAndFraction() {
        val a = intArrayOf(10, 20, 100, 0, 50)
        val b = intArrayOf(10, 80, 100, 5, 10)
        assertEquals(2, ProbePlanner.changedCount(a, b, threshold = 26))
        assertEquals(0.4f, ProbePlanner.changedFraction(a, b, 26), 0.0001f)
        assertEquals(Int.MAX_VALUE, ProbePlanner.changedCount(a, intArrayOf(1, 2), 26))
        assertEquals(0f, ProbePlanner.changedFraction(IntArray(0), IntArray(0), 26), 0.0001f)
    }

    @Test
    fun holeProbeCountAndTailRangeMatchBuildLayout() {
        assertEquals(0, ProbePlanner.holeProbeCount(0))
        assertEquals(3, ProbePlanner.holeProbeCount(6))
        // 9600 个孔超过 2400 上限 → 步长 4，探针数 2400
        assertEquals(2400, ProbePlanner.holeProbeCount(4800 * 2))
        val holes = intArrayOf(50, 60, 55, 65)
        val gridPlusHoles = ProbePlanner.build(300, 300, RectI(0, 0, 300, 300), emptyList(), holes)
        val holeCount = ProbePlanner.holeProbeCount(holes.size)
        assertEquals(2, holeCount)
        val a = IntArray(gridPlusHoles.size / 2) { 100 }
        val b = IntArray(gridPlusHoles.size / 2) { 100 }
        b[b.size - 1] = 200
        b[0] = 200
        val n = a.size
        assertEquals(1, ProbePlanner.changedCountRange(a, b, n - holeCount))
        assertEquals(2, ProbePlanner.changedCount(a, b))
        assertEquals(Int.MAX_VALUE, ProbePlanner.changedCountRange(a, IntArray(2), 0))
    }
}
