package com.longmaotrans.app.core

import android.content.Context
import android.content.SharedPreferences
import android.graphics.RectF

enum class WorkMode(val key: String) {
    GAME("game"), MANGA("manga");

    companion object {
        fun from(key: String?): WorkMode = entries.firstOrNull { it.key == key } ?: GAME
    }
}

enum class DisplayStyle(val key: String) {
    OVERLAY("overlay"), CARD("card");

    companion object {
        fun from(key: String?): DisplayStyle = entries.firstOrNull { it.key == key } ?: OVERLAY
    }
}

enum class TriggerMode(val key: String) {
    MANUAL("manual"), AUTO("auto");

    companion object {
        fun from(key: String?): TriggerMode = entries.firstOrNull { it.key == key } ?: MANUAL
    }
}

enum class OcrQuality(val key: String, val maxSide: Int, val maxPixels: Int, val label: String) {
    FAST("fast", 1280, 1_050_000, "快速"),
    BALANCED("balanced", 1920, 2_400_000, "均衡"),
    SHARP("sharp", 2304, 3_500_000, "精细");

    companion object {
        fun from(key: String?): OcrQuality = entries.firstOrNull { it.key == key } ?: BALANCED
    }
}

enum class FontSizeMode(val key: String, val sp: Int, val label: String) {
    AUTO("auto", 0, "自动"),
    SMALL("small", 11, "小"),
    MEDIUM("medium", 13, "中"),
    LARGE("large", 16, "大");

    companion object {
        fun from(key: String?): FontSizeMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/**
 * 所有可调项集中存于 SharedPreferences；服务与界面读取同一份配置。
 * 识别区域使用归一化坐标（0..1），旋转屏幕后仍然有效。
 */
class SettingsStore(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("longmao_prefs", Context.MODE_PRIVATE)

    var workMode: WorkMode
        get() = WorkMode.from(sp.getString("work_mode", null))
        set(v) = sp.edit().putString("work_mode", v.key).apply()

    var displayStyle: DisplayStyle
        get() = DisplayStyle.from(sp.getString("display_style", null))
        set(v) = sp.edit().putString("display_style", v.key).apply()

    var triggerMode: TriggerMode
        get() = TriggerMode.from(sp.getString("trigger_mode", null))
        set(v) = sp.edit().putString("trigger_mode", v.key).apply()

    var sourceLang: String
        get() = sp.getString("source_lang", "auto") ?: "auto"
        set(v) = sp.edit().putString("source_lang", v).apply()

    var targetLang: String
        get() = sp.getString("target_lang", "zh-CN") ?: "zh-CN"
        set(v) = sp.edit().putString("target_lang", v).apply()

    var ocrQuality: OcrQuality
        get() = OcrQuality.from(sp.getString("ocr_quality", null))
        set(v) = sp.edit().putString("ocr_quality", v.key).apply()

    var fontSizeMode: FontSizeMode
        get() = FontSizeMode.from(sp.getString("font_size", null))
        set(v) = sp.edit().putString("font_size", v.key).apply()

    /** 原位译文最小字号（sp），影响排版二分下限与“向空白扩展”的判定。 */
    var minTextSp: Int
        get() = sp.getInt("min_text_sp", 8).coerceIn(6, 16)
        set(v) = sp.edit().putInt("min_text_sp", v.coerceIn(6, 16)).apply()

    var showOriginal: Boolean
        get() = sp.getBoolean("show_original", false)
        set(v) = sp.edit().putBoolean("show_original", v).apply()

    var autoSettleMs: Int
        get() = sp.getInt("auto_settle_ms", 550).coerceIn(200, 3000)
        set(v) = sp.edit().putInt("auto_settle_ms", v.coerceIn(200, 3000)).apply()

    var cardOpacity: Float
        get() = sp.getFloat("card_opacity", 0.95f).coerceIn(0.4f, 1f)
        set(v) = sp.edit().putFloat("card_opacity", v.coerceIn(0.4f, 1f)).apply()

    /** 归一化识别区域；null 表示全屏。 */
    var regionNorm: RectF?
        get() {
            if (!sp.getBoolean("region_enabled", false)) return null
            val l = sp.getFloat("region_l", 0f)
            val t = sp.getFloat("region_t", 0f)
            val r = sp.getFloat("region_r", 1f)
            val b = sp.getFloat("region_b", 1f)
            if (r - l < 0.02f || b - t < 0.02f) return null
            return RectF(l, t, r, b)
        }
        set(v) {
            val e = sp.edit()
            if (v == null) {
                e.putBoolean("region_enabled", false)
            } else {
                e.putBoolean("region_enabled", true)
                    .putFloat("region_l", v.left.coerceIn(0f, 1f))
                    .putFloat("region_t", v.top.coerceIn(0f, 1f))
                    .putFloat("region_r", v.right.coerceIn(0f, 1f))
                    .putFloat("region_b", v.bottom.coerceIn(0f, 1f))
            }
            e.apply()
        }

    var ballX: Int
        get() = sp.getInt("ball_x", -1)
        set(v) = sp.edit().putInt("ball_x", v).apply()

    var ballY: Int
        get() = sp.getInt("ball_y", -1)
        set(v) = sp.edit().putInt("ball_y", v).apply()

    var ballSizeDp: Int
        get() = sp.getInt("ball_size_dp", 50)
        set(v) = sp.edit().putInt("ball_size_dp", v).apply()

    var cardX: Int
        get() = sp.getInt("card_x", -1)
        set(v) = sp.edit().putInt("card_x", v).apply()

    var cardY: Int
        get() = sp.getInt("card_y", -1)
        set(v) = sp.edit().putInt("card_y", v).apply()

    /** 最近一次自动检测到的源语言，用于启动时预热对应翻译 worker。 */
    var lastSourceLang: String
        get() = sp.getString("last_src_lang", "") ?: ""
        set(v) = sp.edit().putString("last_src_lang", v).apply()

    /** 用户已选择“仍然直接开始”，不再在启动时弹电池策略引导。 */
    var powerGuideAck: Boolean
        get() = sp.getBoolean("power_guide_ack", false)
        set(v) = sp.edit().putBoolean("power_guide_ack", v).apply()

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
