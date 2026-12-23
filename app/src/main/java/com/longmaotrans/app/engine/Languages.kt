package com.longmaotrans.app.engine

data class Language(val code: String, val label: String)

object Languages {
    /** VoxNexus-MT 支持的 33 种语言。 */
    val ALL: List<Language> = listOf(
        Language("zh-CN", "简体中文"),
        Language("zh-TW", "繁體中文"),
        Language("en", "English"),
        Language("ja", "日本語"),
        Language("ko", "한국어"),
        Language("fr", "Français"),
        Language("de", "Deutsch"),
        Language("es", "Español"),
        Language("ru", "Русский"),
        Language("pt", "Português"),
        Language("it", "Italiano"),
        Language("th", "ไทย"),
        Language("vi", "Tiếng Việt"),
        Language("id", "Bahasa Indonesia"),
        Language("ms", "Bahasa Melayu"),
        Language("ar", "العربية"),
        Language("tr", "Türkçe"),
        Language("hi", "हिन्दी"),
        Language("nl", "Nederlands"),
        Language("pl", "Polski"),
        Language("uk", "Українська"),
        Language("cs", "Čeština"),
        Language("he", "עברית"),
        Language("fa", "فارسی"),
        Language("bn", "বাংলা"),
        Language("ta", "தமிழ்"),
        Language("te", "తెలుగు"),
        Language("gu", "ગુજરાતી"),
        Language("ur", "اردو"),
        Language("mr", "मराठी"),
        Language("km", "ភាសាខ្មែរ"),
        Language("my", "မြန်မာ"),
        Language("tl", "Filipino")
    )

    const val AUTO = "auto"

    /** PP-OCRv6 small 词典实际可识别的源文字（中/英/日；词典无韩文等其他文字）。 */
    val OCR_SOURCE_CODES = listOf("zh-CN", "en", "ja")

    fun isOcrSourceSupported(code: String): Boolean = code == AUTO || code in OCR_SOURCE_CODES

    fun label(code: String): String = when (code) {
        AUTO -> "自动检测"
        else -> ALL.firstOrNull { it.code == code }?.label ?: code
    }

    /** VoxNexus CLI 语言代码映射。 */
    fun voxCode(code: String): String = when (code) {
        "zh-CN" -> "zh-Hans"
        "zh-TW" -> "zh-Hant"
        "tl" -> "fil"
        else -> code
    }

    /** 两个语言代码（映射为 VoxNexus 代码后）是否同一种语言。 */
    fun isSameLanguage(a: String, b: String): Boolean = voxCode(a) == voxCode(b)

    /** 目标为中日韩时片段拼接不加空格。 */
    fun joinWithoutSpace(targetCode: String): Boolean = targetCode == "zh-CN" || targetCode == "zh-TW" || targetCode == "ja"

    /**
     * 基于文字脚本的轻量源语言检测：假名 → 日语；谚文 → 韩语；西里尔 → 俄语；
     * 汉字 → 中文；拉丁字母 → 英语。PP-OCRv6 small 词典覆盖中/英/日。
     */
    fun detect(text: String): String {
        var kana = 0
        var hangul = 0
        var cjk = 0
        var latin = 0
        var cyrillic = 0
        for (ch in text) {
            when (ch.code) {
                in 0x3040..0x30FF -> kana++
                in 0xAC00..0xD7AF -> hangul++
                in 0x4E00..0x9FFF -> cjk++
                in 0x0410..0x044F, in 0x0400..0x040F -> cyrillic++
                in 0x41..0x5A, in 0x61..0x7A -> latin++
            }
        }
        // 按脚本占比判定：假名出现即日文；否则比较汉字/拉丁/谚文/西里尔字符数量，
        // 避免中英混合页面（如英文游戏 + 中文系统 UI）因少量汉字被误判成中文
        return when {
            hangul > 0 && hangul >= cjk && hangul >= latin -> "ko"
            kana > 0 -> "ja"
            cyrillic > cjk && cyrillic > latin -> "ru"
            cjk > latin -> "zh-CN"
            latin > 0 -> "en"
            cjk > 0 -> "zh-CN"
            else -> "en"
        }
    }
}
