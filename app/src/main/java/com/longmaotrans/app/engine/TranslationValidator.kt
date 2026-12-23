package com.longmaotrans.app.engine

/**
 * 译文质量校验与清洗（纯逻辑，便于 JVM 单测）：
 *  - 清理结束符/控制符与多余空白；
 *  - 拒绝空译文、过长译文、与原文相同的回声译文、退化重复；
 *  - 按目标语言检查文字脚本（中日韩/韩/俄/阿拉伯/天城文/泰文等），避免输出错语言。
 */
object TranslationValidator {
    data class Result(val ok: Boolean, val text: String, val reason: String = "")

    private val ARTIFACT = Regex("</?s>|<pad>|<unk>|\\[/?INST\\]|<0x[0-9A-Fa-f]+>")
    private val INLINE_WS = Regex("[ \\t\\u00A0]+")
    private val HAN = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF]")
    private val KANA = Regex("[\\u3040-\\u30FF]")
    private val HANGUL = Regex("[\\uAC00-\\uD7AF\\u1100-\\u11FF]")
    private val CYRILLIC = Regex("[\\u0400-\\u04FF]")
    private val ARABIC = Regex("[\\u0600-\\u06FF]")
    private val DEVANAGARI = Regex("[\\u0900-\\u097F]")
    private val THAI = Regex("[\\u0E00-\\u0E7F]")

    private val LATIN_TARGETS = setOf(
        "en", "fr", "de", "es", "pt", "it", "id", "ms", "tr", "nl", "pl", "cs", "vi", "tl"
    )

    fun validate(source: String, translation: String, srcCode: String, tgtCode: String): Result {
        val cleaned = translation
            .replace(ARTIFACT, " ")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(INLINE_WS, " ")
            .trim()
        if (cleaned.isEmpty()) return Result(false, "", "empty")

        val srcLetters = source.count { it.isLetter() }
        if (cleaned.length > source.length * 6 + 80) return Result(false, cleaned, "too-long")

        val letters = cleaned.count { it.isLetter() }
        if (letters == 0) {
            return if (srcLetters > 0) Result(false, cleaned, "no-letters") else Result(true, cleaned)
        }

        val normSrc = normalize(source)
        val normTr = normalize(cleaned)
        if (normSrc == normTr && normSrc.length > 2 && normSrc.any { it.isLetter() }) {
            return Result(false, cleaned, "echo")
        }
        if (hasDegenerateRepeat(cleaned)) return Result(false, cleaned, "repeat")

        if ((tgtCode == "zh-CN" || tgtCode == "zh-TW") && KANA.containsMatchIn(cleaned)) {
            return Result(false, cleaned, "wrong-script")
        }
        val totalLetters = maxOf(1, letters)
        val targetScript = when (tgtCode) {
            "zh-CN", "zh-TW", "ja" -> HAN.findAll(cleaned).count() + KANA.findAll(cleaned).count()
            "ko" -> HANGUL.findAll(cleaned).count()
            "ru", "uk" -> CYRILLIC.findAll(cleaned).count()
            "ar", "fa", "ur" -> ARABIC.findAll(cleaned).count()
            "hi", "mr" -> DEVANAGARI.findAll(cleaned).count()
            "th" -> THAI.findAll(cleaned).count()
            else -> -1
        }
        if (targetScript >= 0) {
            val ratio = targetScript.toFloat() / totalLetters
            if (srcLetters >= 3 && ratio < 0.30f) return Result(false, cleaned, "wrong-script")
        } else if (tgtCode in LATIN_TARGETS) {
            // 拉丁语系目标不应整段输出中日韩文字（原文本身为中日韩时除外）
            val srcCjk = HAN.findAll(source).count() + KANA.findAll(source).count()
            if (srcCjk * 2 <= srcLetters) {
                val outCjk = HAN.findAll(cleaned).count() + KANA.findAll(cleaned).count()
                if (outCjk * 2 > totalLetters) return Result(false, cleaned, "wrong-script")
            }
        }
        return Result(true, cleaned)
    }

    private fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        return sb.toString()
    }

    /** 检测单字符刷屏（同字符连续 ≥8）或同一短语连续重复 ≥3 次。 */
    private fun hasDegenerateRepeat(s: String): Boolean {
        var run = 1
        for (i in 1 until s.length) {
            if (s[i] == s[i - 1] && !s[i].isWhitespace()) {
                run++
                if (run >= 8) return true
            } else {
                run = 1
            }
        }
        val compact = s.replace(" ", "")
        if (compact.length >= 6) {
            val maxLen = compact.length / 3
            for (len in 1..maxLen) {
                val pat = compact.substring(0, len)
                if (pat.all { it == pat[0] }) continue
                var ok = true
                for (k in 2..3) {
                    if (compact.length < len * k || compact.substring(len * (k - 1), len * k) != pat) {
                        ok = false
                        break
                    }
                }
                if (ok) return true
            }
        }
        return false
    }
}
