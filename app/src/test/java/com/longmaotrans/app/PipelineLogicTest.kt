package com.longmaotrans.app

import com.longmaotrans.app.pipeline.OcrLine
import com.longmaotrans.app.pipeline.ScreenPipeline
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineLogicTest {
    private fun line(
        text: String, l: Float, t: Float, r: Float, b: Float,
        conf: Float = 0.9f, vertical: Boolean = false
    ) = OcrLine(text, conf, l, t, r, b, vertical)

    private fun medianH(lines: List<OcrLine>): Float {
        val hs = lines.map { it.height }.sorted()
        return hs[hs.size / 2].coerceAtLeast(8f)
    }

    // ---------------- 分块 ----------------

    @Test
    fun tileStartsCoverAndOverlap() {
        val cases = listOf(500 to 500, 1080 to 1000, 2400 to 1000, 3000 to 1080)
        for ((len, tile) in cases) {
            val overlap = (tile * 0.42f).toInt()
            val starts = ScreenPipeline.tileStarts(len, tile, overlap)
            assertTrue(starts.isNotEmpty())
            assertEquals(0, starts.first())
            val effectiveTile = minOf(tile, len)
            assertEquals(maxOf(0, len - effectiveTile), starts.last())
            for (i in 1 until starts.size) {
                assertTrue("starts must increase", starts[i] > starts[i - 1])
                assertTrue("tiles must overlap", starts[i] < starts[i - 1] + effectiveTile)
            }
            for (pos in 0 until len) {
                assertTrue("covered at $pos", starts.any { pos >= it && pos < it + effectiveTile })
            }
        }
    }

    @Test
    fun buildTilesCoversPageAndRespectsCaps() {
        val tiles = ScreenPipeline.buildTiles(1080, 2400)
        assertEquals(3, tiles.size)
        assertTrue(tiles.all { it.width <= 1280 && it.height <= 1150 })
        for (y in 0 until 2400 step 50) {
            for (x in 0 until 1080 step 120) {
                assertTrue(tiles.any { x >= it.left && x < it.right && y >= it.top && y < it.bottom })
            }
        }
    }

    @Test
    fun buildTilesSplitsWidePagesToo() {
        val tiles = ScreenPipeline.buildTiles(1600, 900)
        assertTrue(tiles.size >= 2)
        assertTrue(tiles.all { it.width <= 1280 && it.height <= 1150 })
        assertTrue(tiles.any { it.left == 0 && it.right == 1280 })
        assertTrue(tiles.any { it.right == 1600 })
    }

    @Test
    fun buildTilesLargePageStaysCompact() {
        val tiles = ScreenPipeline.buildTiles(3200, 2000)
        assertEquals(6, tiles.size)
        assertTrue(tiles.all { it.width <= 1280 && it.height <= 1150 })
        for (y in 0 until 2000 step 100) {
            for (x in 0 until 3200 step 200) {
                assertTrue(tiles.any { x >= it.left && x < it.right && y >= it.top && y < it.bottom })
            }
        }
    }

    // ---------------- 分块 RGB 切片 ----------------

    @Test
    fun toRgbRegionExtractsTileSlice() {
        val w = 6
        val h = 5
        val pixels = IntArray(w * h) { i -> 0xFF000000.toInt() or ((i * 3) shl 16) or ((i * 5) shl 8) or (i * 7) }
        val left = 1
        val top = 1
        val tw = 3
        val th = 2
        val rgb = ScreenPipeline.toRgbRegion(pixels, w, left, top, tw, th)
        assertEquals(tw * th * 3, rgb.size)
        var di = 0
        for (y in 0 until th) {
            for (x in 0 until tw) {
                val p = pixels[(top + y) * w + (left + x)]
                assertEquals(((p shr 16) and 0xFF).toByte(), rgb[di++])
                assertEquals(((p shr 8) and 0xFF).toByte(), rgb[di++])
                assertEquals((p and 0xFF).toByte(), rgb[di++])
            }
        }
    }

    @Test
    fun toRgbRegionFullPageMatchesToRgb() {
        val pixels = intArrayOf(0x112233, 0x445566, 0x778899.toInt(), 0xAABBCC.toInt())
        assertArrayEquals(ScreenPipeline.toRgb(pixels), ScreenPipeline.toRgbRegion(pixels, 2, 0, 0, 2, 2))
    }

    // ---------------- 分块去重 ----------------

    @Test
    fun mergeTiledLinesPrefersLongerTextAndUnionsBox() {
        val a = line("ab", 100f, 100f, 160f, 120f, conf = 0.8f)
        val b = line("abcd", 98f, 100f, 164f, 120f, conf = 0.6f)
        val merged = ScreenPipeline.mergeTiledLines(listOf(a, b))
        assertEquals(1, merged.size)
        assertEquals("abcd", merged[0].text)
        assertEquals(98f, merged[0].left, 0.01f)
        assertEquals(164f, merged[0].right, 0.01f)
    }

    @Test
    fun mergeTiledLinesPrefersKanjiOverFuriganaKanaOnSameBox() {
        val kana = line("しょうち", 100f, 100f, 130f, 240f, conf = 0.99f, vertical = true)
        val kanji = line("承知！！", 99f, 101f, 131f, 243f, conf = 0.85f, vertical = true)
        val merged = ScreenPipeline.mergeTiledLines(listOf(kana, kanji))
        assertEquals(1, merged.size)
        assertEquals("承知！！", merged[0].text)
        assertTrue(merged[0].vertical)
    }

    @Test
    fun mergeTiledLinesDropsDuplicateAndKeepsDisjoint() {
        val a = line("hello", 10f, 10f, 80f, 30f, conf = 0.9f)
        val dup = line("hello", 11f, 10f, 81f, 30f, conf = 0.7f)
        val far = line("world", 300f, 300f, 400f, 330f, conf = 0.9f)
        val merged = ScreenPipeline.mergeTiledLines(listOf(a, dup, far))
        assertEquals(2, merged.size)
        assertEquals("hello", merged[0].text)
        assertEquals("world", merged[1].text)
    }

    // ---------------- 竖排断列合并 ----------------

    @Test
    fun mergeVerticalColumnsJoinsSplitColumnOnly() {
        val top = line("こんに", 100f, 100f, 130f, 220f, vertical = true)
        val bottom = line("ちは", 101f, 224f, 131f, 300f, vertical = true)
        val other = line("さようなら", 200f, 100f, 230f, 300f, vertical = true)
        val res = ScreenPipeline.mergeVerticalColumns(listOf(top, bottom, other))
        assertEquals(2, res.size)
        val merged = res.first { it.text.contains("こんに") }
        assertEquals("こんにちは", merged.text)
        assertEquals(100f, merged.top, 0.01f)
        assertEquals(300f, merged.bottom, 0.01f)
        assertTrue(res.any { it.text == "さようなら" })
    }

    @Test
    fun mergeVerticalColumnsRejectsDifferentWidthAlignment() {
        val top = line("あ", 100f, 100f, 130f, 200f, vertical = true)
        val bottom = line("い", 90f, 204f, 140f, 290f, vertical = true)
        val res = ScreenPipeline.mergeVerticalColumns(listOf(top, bottom))
        assertEquals(2, res.size)
    }

    @Test
    fun mergeVerticalColumnsRejectsDistantGap() {
        val top = line("あ", 100f, 100f, 130f, 200f, vertical = true)
        val bottom = line("い", 100f, 260f, 130f, 360f, vertical = true)
        val res = ScreenPipeline.mergeVerticalColumns(listOf(top, bottom))
        assertEquals(2, res.size)
    }

    // ---------------- 注音过滤 ----------------

    @Test
    fun filterRubyRemovesFuriganaKeepsKanaDialogue() {
        val base = line("漢字", 100f, 100f, 200f, 140f)
        val ruby = line("かんじ", 100f, 80f, 160f, 100f)
        val kanaA = line("こんにちは", 300f, 300f, 420f, 345f)
        val kanaB = line("げんき", 300f, 280f, 350f, 302f)
        val list = mutableListOf(base, ruby, kanaA, kanaB)
        ScreenPipeline.filterRuby(list)
        assertEquals(3, list.size)
        assertTrue(list.any { it.text == "漢字" })
        assertTrue(list.any { it.text == "こんにちは" })
        assertTrue(list.any { it.text == "げんき" })
        assertFalse(list.any { it.text == "かんじ" })
    }

    @Test
    fun filterRubyKeepsSameSizeKana() {
        val base = line("日本語", 100f, 100f, 220f, 140f)
        val sameSize = line("にほんご", 100f, 60f, 220f, 100f)
        val list = mutableListOf(base, sameSize)
        ScreenPipeline.filterRuby(list)
        assertEquals(2, list.size)
    }

    @Test
    fun filterRubyKeepsVerticalKanaDialogueColumn() {
        val base = line("今日もいい天気だね", 700f, 180f, 744f, 1180f, vertical = true)
        val kanaCol = line("おはよう", 820f, 180f, 864f, 460f, vertical = true)
        val ruby = line("きょう", 746f, 180f, 764f, 400f, vertical = true)
        val list = mutableListOf(base, kanaCol, ruby)
        ScreenPipeline.filterRuby(list)
        assertEquals(2, list.size)
        assertTrue(list.any { it.text == "今日もいい天気だね" })
        assertTrue(list.any { it.text == "おはよう" })
        assertFalse(list.any { it.text == "きょう" })
    }

    // ---------------- 游戏段落合并 ----------------

    @Test
    fun groupGameMergesParagraphAndKeepsFarBlockSeparate() {
        val l1 = line("Hello", 100f, 100f, 300f, 130f)
        val l2 = line("world", 100f, 135f, 280f, 165f)
        val far = line("OK", 500f, 500f, 540f, 530f)
        val lines = listOf(l1, l2, far)
        val units = ScreenPipeline.groupGame(lines, medianH(lines))
        assertEquals(2, units.size)
        assertEquals("Hello world", units[0].text)
        assertEquals("OK", units[1].text)
        assertEquals(98f, units[0].box.left, 0.01f)
        assertEquals(302f, units[0].box.right, 0.01f)
        assertEquals(98f, units[0].box.top, 0.01f)
        assertEquals(167f, units[0].box.bottom, 0.01f)
        assertEquals(69f, units[0].box.height, 0.01f)
    }

    @Test
    fun groupGameMergesParagraphWithSmallGlobalMedian() {
        // 页面混有大量小号 UI 文字（拉低 medH）时，正文多行仍应合并为一段
        val ui1 = line("tab1", 10f, 10f, 60f, 26f)
        val ui2 = line("tab2", 70f, 10f, 120f, 26f)
        val l1 = line("Welcome to the ancient forest! The princess was", 100f, 300f, 1300f, 360f)
        val l2 = line("captured by the dragon last night. Will you accept this", 100f, 375f, 1300f, 435f)
        val l3 = line("dangerous quest?", 100f, 450f, 520f, 510f)
        val lines = listOf(ui1, ui2, l1, l2, l3)
        val units = ScreenPipeline.groupGame(lines, medianH(lines))
        val para = units.firstOrNull { it.text.startsWith("Welcome") }
        assertTrue(para != null)
        assertEquals("Welcome to the ancient forest! The princess was captured by the dragon last night. Will you accept this dangerous quest?", para!!.text)
    }

    @Test
    fun groupGameDoesNotMergeRightAlignedButtonIntoDialogue() {
        val l1 = line("Welcome to the ancient forest! The princess was", 100f, 300f, 1300f, 360f)
        val btn = line("[ Press A to continue ]", 1900f, 250f, 2900f, 300f)
        val units = ScreenPipeline.groupGame(listOf(btn, l1), 60f)
        assertEquals(2, units.size)
    }

    @Test
    fun groupGameOrdersSplitSameLineLeftToRight() {
        val l1 = line("Welcome to the ancient forest! The princess was", 100f, 300f, 1300f, 360f)
        // 同一视觉行被检测成左右两段，右段 top 略高于左段
        val l2right = line("last night. Will you accept this", 800f, 371f, 1300f, 431f)
        val l2left = line("captured by the dragon", 100f, 375f, 760f, 435f)
        val l3 = line("dangerous quest?", 100f, 450f, 520f, 510f)
        val units = ScreenPipeline.groupGame(listOf(l1, l2right, l2left, l3), 60f)
        assertEquals(1, units.size)
        assertEquals(
            "Welcome to the ancient forest! The princess was captured by the dragon last night. Will you accept this dangerous quest?",
            units[0].text
        )
    }

    @Test
    fun groupGameJoinsCjkWithoutSpace() {
        val l1 = line("你好", 100f, 100f, 200f, 130f)
        val l2 = line("世界", 100f, 134f, 200f, 164f)
        val units = ScreenPipeline.groupGame(listOf(l1, l2), medianH(listOf(l1, l2)))
        assertEquals(1, units.size)
        assertEquals("你好世界", units[0].text)
    }

    // ---------------- 漫画聚类与阅读顺序 ----------------

    @Test
    fun groupMangaClustersColumnsInRightToLeftOrder() {
        val right1 = line("あいう", 120f, 40f, 150f, 140f, vertical = true)
        val right2 = line("えお", 120f, 144f, 150f, 230f, vertical = true)
        val left = line("かきくけこ", 10f, 40f, 36f, 230f, vertical = true)
        val lines = listOf(right1, right2, left)
        val units = ScreenPipeline.groupManga(lines, medianH(lines))
        assertEquals(2, units.size)
        assertEquals("あいうえお", units[0].text)
        assertEquals("かきくけこ", units[1].text)
        assertTrue(units[0].vertical)
    }

    @Test
    fun dedupeContainedDropsOverlappingFragmentText() {        val full = line("ちょっと待って", 150f, 300f, 190f, 700f, conf = 0.99f, vertical = true)
        val frag = line("よっと待って", 152f, 380f, 190f, 700f, conf = 0.95f, vertical = true)
        val other = line("そんなはずない", 100f, 300f, 140f, 700f, conf = 0.99f, vertical = true)
        val list = mutableListOf(full, frag, other)
        ScreenPipeline.dedupeTextContained(list)
        assertEquals(2, list.size)
        assertTrue(list.any { it.text == "ちょっと待って" })
        assertTrue(list.any { it.text == "そんなはずない" })
    }

    @Test
    fun groupMangaReadsRowsTopToBottomThenRightToLeft() {        val topRight = line("一", 150f, 20f, 180f, 60f, vertical = true)
        val topLeft = line("二", 40f, 20f, 70f, 60f, vertical = true)
        val bottom = line("三", 90f, 200f, 130f, 240f, vertical = true)
        val lines = listOf(topLeft, bottom, topRight)
        val units = ScreenPipeline.groupManga(lines, medianH(lines))
        assertEquals(3, units.size)
        assertEquals("一", units[0].text)
        assertEquals("二", units[1].text)
        assertEquals("三", units[2].text)
    }

    @Test
    fun groupMangaKeepsVerticalAndHorizontalFreeTextSeparate() {
        val col = line("ちょっと待って", 150f, 300f, 190f, 700f, conf = 0.99f, vertical = true)
        val toast = line("译文显示原位覆盖", 120f, 450f, 230f, 485f, conf = 0.99f)
        val units = ScreenPipeline.groupManga(listOf(col, toast), 36f)
        assertEquals(2, units.size)
        assertEquals("ちょっと待って", units.first { it.vertical }.text)
        assertEquals("译文显示原位覆盖", units.first { !it.vertical }.text)
    }

    @Test
    fun groupFreeVerticalMergesAdjacentColumnsRightToLeft() {
        val right = line("あいう", 180f, 100f, 210f, 300f, vertical = true)
        val left = line("えお", 140f, 100f, 170f, 300f, vertical = true)
        assertEquals(1, ScreenPipeline.groupFreeVertical(listOf(left, right)).size)
        val units = ScreenPipeline.groupManga(listOf(left, right), 30f)
        assertEquals(1, units.size)
        assertEquals("あいうえお", units[0].text)
    }

    @Test
    fun groupMangaSeparatesDistantVerticalBlocksAndAttachesTopLabel() {
        val v1 = line("いたします！", 460f, 300f, 500f, 600f, conf = 0.99f, vertical = true)
        val topLabel = line("失礼", 480f, 302f, 580f, 352f, conf = 0.99f)
        val v2a = line("姫様を", 720f, 340f, 760f, 460f, conf = 0.99f, vertical = true)
        val v2b = line("安全な", 660f, 340f, 700f, 460f, conf = 0.99f, vertical = true)
        val units = ScreenPipeline.groupManga(listOf(v1, topLabel, v2a, v2b), 40f)
        assertEquals(2, units.size)
        assertTrue(units.none { it.bubble })
        val left = units.first { it.box.left < 500f }
        assertEquals("失礼いたします！", left.text)
        val right = units.first { it.box.left > 600f }
        assertEquals("姫様を安全な", right.text)
    }

    @Test
    fun groupMangaExpandsBoxToCoverDroppedRuby() {
        val col = line("承知！", 200f, 200f, 240f, 460f, conf = 0.99f, vertical = true)
        val ruby = line("しょうち", 246f, 205f, 262f, 420f, conf = 0.9f, vertical = true)
        val units = ScreenPipeline.groupManga(listOf(col), 30f, listOf(ruby))
        assertEquals(1, units.size)
        assertEquals("承知！", units[0].text)
        assertTrue(units[0].box.right >= 262f)
    }

    @Test
    fun groupGameGroupsVerticalColumnsRightToLeft() {
        val right = line("こんにちは", 180f, 100f, 210f, 400f, conf = 0.99f, vertical = true)
        val left = line("世界", 140f, 100f, 170f, 300f, conf = 0.99f, vertical = true)
        val units = ScreenPipeline.groupGame(listOf(left, right), 30f)
        assertEquals(1, units.size)
        assertEquals("こんにちは世界", units[0].text)
        assertTrue(units[0].vertical)
    }

    @Test
    fun usableLineFilterDropsIconsUrlsAndLowConfidence() {
        assertFalse(ScreenPipeline.isUsableLine(line("C", 100f, 100f, 140f, 140f, conf = 1f)))
        assertFalse(ScreenPipeline.isUsableLine(line("X", 100f, 100f, 140f, 140f, conf = 0.99f)))
        assertFalse(ScreenPipeline.isUsableLine(line("G244", 100f, 100f, 160f, 130f, conf = 0.51f)))
        assertFalse(ScreenPipeline.isUsableLine(line("127.0.0.1:8781/click.html", 100f, 100f, 500f, 130f, conf = 0.99f)))
        assertFalse(ScreenPipeline.isUsableLine(line("http:/", 100f, 100f, 200f, 130f, conf = 0.99f)))
        assertFalse(ScreenPipeline.isUsableLine(line("K/s", 100f, 100f, 150f, 120f, conf = 0.9f)))
        assertFalse(ScreenPipeline.isUsableLine(line("…", 100f, 100f, 150f, 120f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("Tap here to test touch", 100f, 100f, 500f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("おはよう", 100f, 100f, 130f, 170f, conf = 0.99f, vertical = true)))
        assertTrue(ScreenPipeline.isUsableLine(line("第1話はじまり", 100f, 100f, 300f, 140f, conf = 0.99f)))
        assertFalse(ScreenPipeline.isUsableLine(line("AI", 100f, 100f, 140f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("HP 120/200", 100f, 100f, 300f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("Mira", 100f, 100f, 200f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("YES", 100f, 100f, 180f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("NO", 100f, 100f, 160f, 140f, conf = 0.99f)))
        assertFalse(ScreenPipeline.isUsableLine(line("EXP", 100f, 100f, 180f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("承知！", 100f, 100f, 140f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("場所へ！", 100f, 100f, 140f, 140f, conf = 0.99f)))
        // 状态栏小号短文本
        assertTrue(ScreenPipeline.isStatusBarNoise(line("20:23", 1400f, 10f, 1560f, 45f, conf = 0.9f), 1000))
        assertFalse(ScreenPipeline.isStatusBarNoise(line("Tap here", 100f, 300f, 400f, 360f, conf = 0.99f), 1000))
    }

    @Test
    fun groupGameMatchesBestParagraphAcrossColumns() {
        val l1 = line("Hello there", 100f, 100f, 600f, 140f)
        val r1 = line("Right column", 700f, 110f, 1100f, 150f)
        val l2 = line("how are you", 100f, 150f, 600f, 190f)
        val r2 = line("continues here", 700f, 160f, 1100f, 200f)
        val units = ScreenPipeline.groupGame(listOf(l1, r1, l2, r2), 40f)
        assertEquals(2, units.size)
        val left = units.first { it.box.left < 200f }
        val right = units.first { it.box.left > 650f }
        assertEquals("Hello there how are you", left.text)
        assertEquals("Right column continues here", right.text)
    }

    @Test
    fun cleanOcrTextStripsDecorativeEdgesButKeepsInnerText() {
        assertEquals("Hello world", ScreenPipeline.cleanOcrText("|｜ Hello world ▶"))
        assertEquals("Tap to start", ScreenPipeline.cleanOcrText("▌ Tap to start ▍"))
        assertEquals("こんにちは", ScreenPipeline.cleanOcrText("★ こんにちは ★"))
        assertEquals("A | B", ScreenPipeline.cleanOcrText("A | B"))
    }

    @Test
    fun usableLineDropsDecorationHeavyNoise() {
        assertFalse(ScreenPipeline.isUsableLine(line("ab.....", 100f, 100f, 300f, 140f, conf = 0.99f)))
        assertTrue(ScreenPipeline.isUsableLine(line("Tap here...", 100f, 100f, 300f, 140f, conf = 0.99f)))
    }

    @Test
    fun freeHorizontalGroupsParagraphAndKeepsFragmentsInRow() {
        val l1a = line("Welcome to the ancient", 100f, 100f, 600f, 140f)
        val l1b = line("forest!", 610f, 102f, 720f, 142f)
        val l2 = line("The princess was captured", 100f, 148f, 620f, 188f)
        val groups = ScreenPipeline.groupFreeHorizontal(listOf(l2, l1b, l1a))
        assertEquals(1, groups.size)
        assertEquals("Welcome to the ancient forest! The princess was captured", ScreenPipeline.joinCjkAware(groups[0].map { it.text }))
    }

    @Test
    fun betterOcrCandidateAcceptsClearImprovementsOnly() {
        // 置信度明显提高 / 长度更完整且置信度接近 → 采用
        assertTrue(ScreenPipeline.betterOcrCandidate("Helo wrld", 0.55f, "Hello world", 0.86f))
        assertTrue(ScreenPipeline.betterOcrCandidate("Tap", 0.5f, "Tap here", 0.60f))
        assertTrue(ScreenPipeline.betterOcrCandidate("Hello world", 0.88f, "Hello world", 0.93f))
        // 更短且更低置信度、无意义文本、仅置信度微升 → 拒绝
        assertFalse(ScreenPipeline.betterOcrCandidate("Hello world", 0.88f, "Hello", 0.70f))
        assertFalse(ScreenPipeline.betterOcrCandidate("Tap here", 0.60f, "…", 0.99f))
        assertFalse(ScreenPipeline.betterOcrCandidate("Hello world", 0.90f, "Hello world", 0.92f))
        assertFalse(ScreenPipeline.betterOcrCandidate("Tap here", 0.80f, "Tap", 0.70f))
    }
}
