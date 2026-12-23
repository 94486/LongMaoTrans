package com.longmaotrans.app

import com.longmaotrans.app.engine.TranslationValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationValidatorTest {
    @Test
    fun acceptsNormalTranslationAndCleansWhitespace() {
        val r = TranslationValidator.validate("Tap here to test touch", "  点击此处   测试触摸功能 \n", "en", "zh-CN")
        assertTrue(r.ok)
        assertEquals("点击此处 测试触摸功能", r.text)
    }

    @Test
    fun rejectsEmptyAndTooLong() {
        assertFalse(TranslationValidator.validate("Hello world", "   ", "en", "zh-CN").ok)
        val long = "你好世界".repeat(200)
        assertFalse(TranslationValidator.validate("Hello world", long, "en", "zh-CN").ok)
    }

    @Test
    fun rejectsEchoTranslation() {
        val r = TranslationValidator.validate("Tap here to test touch", "Tap here to test touch!", "en", "zh-CN")
        assertFalse(r.ok)
        assertEquals("echo", r.reason)
    }

    @Test
    fun rejectsWrongTargetScript() {
        val r = TranslationValidator.validate("Good morning everyone", "Bonjour tout le monde", "en", "zh-CN")
        assertFalse(r.ok)
        assertEquals("wrong-script", r.reason)
        val r2 = TranslationValidator.validate("Good morning everyone", "Good morning everyone", "en", "ko")
        assertFalse(r2.ok)
    }

    @Test
    fun rejectsDegenerateRepeat() {
        val r = TranslationValidator.validate("Hello world", "aaaaaaaaaaaa", "en", "en")
        assertFalse(r.ok)
        val r2 = TranslationValidator.validate("Hello world", "你好你好你好", "en", "zh-CN")
        assertFalse(r2.ok)
    }

    @Test
    fun acceptsJapaneseKoreanRussianTargets() {
        assertTrue(TranslationValidator.validate("Hello world", "こんにちは世界", "en", "ja").ok)
        assertTrue(TranslationValidator.validate("Hello world", "안녕하세요 세계", "en", "ko").ok)
        assertTrue(TranslationValidator.validate("Hello world", "Привет мир", "en", "ru").ok)
        assertTrue(TranslationValidator.validate("你好世界", "Hello world", "zh-CN", "en").ok)
    }

    @Test
    fun rejectsKanaLeftoversForChineseTarget() {
        val r = TranslationValidator.validate("しょうち", "浅ち", "ja", "zh-CN")
        assertFalse(r.ok)
        assertEquals("wrong-script", r.reason)
        assertTrue(TranslationValidator.validate("しょうち", "しょうち", "ja", "zh-TW").ok.not())
    }

    @Test
    fun stripsModelArtifacts() {
        val r = TranslationValidator.validate("Hello world", "你好世界</s>", "en", "zh-CN")
        assertTrue(r.ok)
        assertEquals("你好世界", r.text)
    }
}
