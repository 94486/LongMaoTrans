package com.longmaotrans.app

import com.longmaotrans.app.overlay.OverlayLayout
import com.longmaotrans.app.overlay.OverlayText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class OverlayLayoutTest {
    private fun rect(l: Float, t: Float, r: Float, b: Float) = com.longmaotrans.app.overlay.FRect(l, t, r, b)

    private fun overlap(a: com.longmaotrans.app.overlay.FRect, b: com.longmaotrans.app.overlay.FRect): Boolean =
        a.left < b.right - 0.01f && a.right > b.left + 0.01f && a.top < b.bottom - 0.01f && a.bottom > b.top + 0.01f

    /** 与渲染器一致：在 slot 内按 prefW 与原高度居中放置面板。 */
    private fun panelOf(slot: OverlayLayout.Slot, src: com.longmaotrans.app.overlay.FRect, padY: Float): com.longmaotrans.app.overlay.FRect {
        val w = slot.prefW.coerceAtMost(slot.bounds.width)
        val left = (slot.anchorCx - w * 0.5f).coerceIn(slot.bounds.left, max(slot.bounds.left, slot.bounds.right - w))
        val h = min(src.height + 2 * padY, slot.bounds.height)
        val top = (slot.anchorCy - h * 0.5f).coerceIn(slot.bounds.top, max(slot.bounds.top, slot.bounds.bottom - h))
        return rect(left, top, left + w, top + h)
    }

    @Test fun singleBlockCoversSourceAndKeepsPaddingInsideScreen() {
        val src = rect(100f, 200f, 300f, 260f)
        val slots = OverlayLayout.resolve(
            listOf(OverlayLayout.Block(src)),
            viewW = 1080f, viewH = 2400f, margin = 4f, padX = 5f, padY = 4f
        )
        val s = slots[0]
        assertEquals(OverlayLayout.Align.CENTER, s.align)
        assertEquals(210f, s.prefW, 0.01f)
        assertTrue(s.bounds.left <= src.left && s.bounds.right >= src.right)
        assertTrue(s.bounds.top <= src.top && s.bounds.bottom >= src.bottom)
    }

    @Test fun wideDesiredWidthStopsAtNeighborAndAlignsToSource() {
        val a = OverlayLayout.Block(rect(100f, 100f, 200f, 160f))
        val b = OverlayLayout.Block(rect(320f, 100f, 420f, 160f))
        val gap = 2f
        val slots = OverlayLayout.resolve(
            listOf(a, b), viewW = 800f, viewH = 800f, margin = 4f, padX = 5f, padY = 4f, gap = gap,
            minWidth = { if (it == 0) 500f else 0f }
        )
        val sa = slots[0]
        val sb = slots[1]
        // A 只能扩展到 B 之前
        assertTrue(sa.bounds.right <= 320f - gap + 0.01f)
        assertTrue(sa.prefW >= 210f) // 至少覆盖自身 + 内边距
        assertTrue(sb.bounds.left >= 200f + gap - 0.01f || sb.bounds.left <= sa.bounds.left)
        val pa = panelOf(sa, a.src, 4f)
        val pb = panelOf(sb, b.src, 4f)
        assertFalse(overlap(pa, pb))
        // 面板不得盖住对方原文
        assertFalse(pa.right > b.src.left + 0.01f)
        assertFalse(pb.left < a.src.right - 0.01f)
    }

    @Test fun verticalStackedBlocksDoNotOverlap() {
        val a = OverlayLayout.Block(rect(100f, 100f, 300f, 180f))
        val b = OverlayLayout.Block(rect(100f, 230f, 300f, 310f))
        val slots = OverlayLayout.resolve(
            listOf(a, b), viewW = 600f, viewH = 600f, margin = 4f, padX = 5f, padY = 4f, gap = 2f,
            minWidth = { 500f }
        )
        val pa = panelOf(slots[0], a.src, 4f)
        val pb = panelOf(slots[1], b.src, 4f)
        assertFalse(overlap(pa, pb))
        assertTrue(slots[0].bounds.bottom <= b.src.top - 2f + 0.01f)
        assertTrue(slots[1].bounds.top >= a.src.bottom + 2f - 0.01f)
    }

    @Test fun tightAdjacentBubblesKeepTheirOwnBounds() {
        val a = OverlayLayout.Block(rect(50f, 50f, 150f, 150f), bubble = true)
        val b = OverlayLayout.Block(rect(152f, 50f, 252f, 150f), bubble = true)
        val slots = OverlayLayout.resolve(
            listOf(a, b), viewW = 300f, viewH = 300f, margin = 4f, padX = 5f, padY = 4f, gap = 2f,
            minWidth = { 400f }
        )
        val pa = panelOf(slots[0], a.src, 4f)
        val pb = panelOf(slots[1], b.src, 4f)
        assertFalse(overlap(pa, pb))
        assertTrue(pa.width >= 100f && pb.width >= 100f)
    }

    @Test fun randomScenesNeverProduceOverlappingPanels() {
        val rnd = java.util.Random(42)
        repeat(60) {
            val blocks = ArrayList<OverlayLayout.Block>()
            var y = 20f
            repeat(6) {
                val x = 20f + rnd.nextInt(300)
                val w = 80f + rnd.nextInt(160)
                val h = 40f + rnd.nextInt(80)
                blocks.add(OverlayLayout.Block(rect(x, y, x + w, y + h)))
                y += h + 10f + rnd.nextInt(30)
            }
            val widths = IntArray(6) { rnd.nextInt(500) }
            val slots = OverlayLayout.resolve(
                blocks, viewW = 600f, viewH = 1600f, margin = 4f, padX = 5f, padY = 4f,
                minWidth = { widths[it].toFloat() }
            )
            val panels = slots.mapIndexed { i, s -> panelOf(s, blocks[i].src, 4f) }
            // 面板在自身 bounds 内长到最大（占满上下界）时的包络矩形，实际面板必在其内部
            val maxPanels = slots.map { s ->
                val w = s.prefW.coerceAtMost(s.bounds.width)
                val l = (s.anchorCx - w * 0.5f).coerceIn(s.bounds.left, max(s.bounds.left, s.bounds.right - w))
                rect(l, s.bounds.top, l + w, s.bounds.bottom)
            }
            for (i in panels.indices) {
                assertTrue("panel must cover its source", panels[i].left <= blocks[i].src.left + 0.01f && panels[i].right >= blocks[i].src.right - 0.01f)
                for (j in i + 1 until panels.size) {
                    assertFalse("overlap $i/$j: ${panels[i]} vs ${panels[j]}", overlap(panels[i], panels[j]))
                    assertFalse(
                        "max-height envelopes overlap $i/$j: ${maxPanels[i]} vs ${maxPanels[j]}",
                        overlap(maxPanels[i], maxPanels[j])
                    )
                }
            }
        }
    }

    @Test fun alignFollowsSourceLines() {
        val left = OverlayLayout.inferAlign(listOf(rect(10f, 0f, 200f, 20f), rect(10f, 25f, 150f, 45f), rect(10f, 50f, 90f, 70f)), false)
        assertEquals(OverlayLayout.Align.LEFT, left)
        val center = OverlayLayout.inferAlign(listOf(rect(50f, 0f, 250f, 20f), rect(80f, 25f, 220f, 45f), rect(110f, 50f, 190f, 70f)), false)
        assertEquals(OverlayLayout.Align.CENTER, center)
        val right = OverlayLayout.inferAlign(listOf(rect(100f, 0f, 300f, 20f), rect(150f, 25f, 300f, 45f), rect(210f, 50f, 300f, 70f)), false)
        assertEquals(OverlayLayout.Align.RIGHT, right)
        val vertical = OverlayLayout.inferAlign(listOf(rect(0f, 0f, 20f, 100f), rect(30f, 0f, 50f, 90f)), true)
        assertEquals(OverlayLayout.Align.CENTER, vertical)
        val single = OverlayLayout.inferAlign(listOf(rect(0f, 0f, 100f, 20f)), false)
        assertEquals(OverlayLayout.Align.CENTER, single)
    }

    @Test fun unbreakableRunsKeepLatinWordsWholeButSplitCjk() {
        val runs = OverlayText.unbreakableRuns("Hello wonderful world")
        assertEquals(listOf("Hello", "wonderful", "world"), runs)
        val cjk = OverlayText.unbreakableRuns("你好世界")
        assertTrue(cjk.size >= 2)
        assertEquals("你好世界", cjk.joinToString(""))
        assertTrue(OverlayText.unbreakableRuns("  ").isEmpty())
    }
}