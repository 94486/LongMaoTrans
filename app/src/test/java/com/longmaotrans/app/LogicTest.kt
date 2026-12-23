package com.longmaotrans.app

import com.longmaotrans.app.engine.Languages
import com.longmaotrans.app.engine.VoxEngine
import com.longmaotrans.app.pipeline.ScreenPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    @Test
    fun detectLanguages() {
        assertEquals("ja", Languages.detect("こんにちは世界"))
        assertEquals("zh-CN", Languages.detect("你好世界"))
        assertEquals("en", Languages.detect("Hello world"))
        assertEquals("ko", Languages.detect("안녕하세요"))
        assertEquals("ru", Languages.detect("Привет мир"))
    }

    @Test
    fun detectMixedScriptsByDominance() {
        // 英文游戏正文 + 少量中文浏览器/系统 UI 文字 → 仍应判为英文
        assertEquals("en", Languages.detect("新标签页 Welcome to the ancient forest! The princess was captured by the dragon last night."))
        // 中文为主 + 少量英文 → 中文
        assertEquals("zh-CN", Languages.detect("今天是美好的一天，我们一起去公园散步吧。Hello!"))
        // 日文汉字为主但含假名 → 日语
        assertEquals("ja", Languages.detect("今日はいい天気ですね。明日も晴れるといいな。"))
        // 韩文为主 → 韩语
        assertEquals("ko", Languages.detect("안녕하세요 오늘 날씨가 좋네요 ABC"))
    }

    @Test
    fun voxLanguageCodes() {
        assertEquals("zh-Hans", Languages.voxCode("zh-CN"))
        assertEquals("zh-Hant", Languages.voxCode("zh-TW"))
        assertEquals("fil", Languages.voxCode("tl"))
        assertEquals("ja", Languages.voxCode("ja"))
    }

    @Test
    fun splitVoxLineAtPunctuation() {
        val line = "这是一段比较长的中文句子，用来测试切分逻辑。".repeat(6)
        val pieces = VoxEngine.splitVoxLine(line, 120)
        assert(pieces.size > 1)
        assert(pieces.all { it.length <= 120 })
        assertEquals(line.replace(" ", ""), pieces.joinToString("").replace(" ", ""))
    }

    @Test
    fun splitVoxLineShort() {
        val pieces = VoxEngine.splitVoxLine("hello world")
        assertEquals(listOf("hello world"), pieces)
    }

    @Test
    fun splitVoxLinePrefersSentenceEndOverLaterComma() {
        val head = "第一句话已经完整地结束了。"
        val line = head + "第二句很长很长，" + "有".repeat(50) + "。"
        val pieces = VoxEngine.splitVoxLine(line, 48)
        assertTrue(pieces.size > 1)
        assertEquals(head, pieces[0])
        assertTrue(pieces.all { it.length <= 48 })
        assertEquals(line, pieces.joinToString(""))
    }

    @Test
    fun splitVoxLineDoesNotBreakInsideQuotes() {
        val quoted = "他说「这个秘密非常非常重要，千万不要告诉别人」，"
        val line = quoted + "后面".repeat(20)
        val pieces = VoxEngine.splitVoxLine(line, 40)
        assertTrue(pieces.size > 1)
        assertEquals(quoted, pieces[0])
        assertTrue(pieces.all { it.length <= 40 })
        assertEquals(line, pieces.joinToString(""))
    }

    @Test
    fun splitVoxLineKeepsDecimalNumbersIntact() {
        val line = "abc " + "x".repeat(10) + " 1.23456 " + "y".repeat(40)
        val pieces = VoxEngine.splitVoxLine(line, 25)
        assertTrue(pieces.size > 1)
        assertTrue("pieces=$pieces", pieces[0].contains("1.23456"))
        assertEquals(line.replace(" ", ""), pieces.joinToString("").replace(" ", ""))
    }

    @Test
    fun joinCjkAware() {
        assertEquals("こんにちは世界", ScreenPipeline.joinCjkAware(listOf("こんにちは", "世界")))
        assertEquals("Hello world", ScreenPipeline.joinCjkAware(listOf("Hello", "world")))
        assertEquals("你好世界", ScreenPipeline.joinCjkAware(listOf("你好", "世界")))
    }
}
