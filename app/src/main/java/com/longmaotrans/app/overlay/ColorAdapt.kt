package com.longmaotrans.app.overlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 自适应配色（纯逻辑，可 JVM 单测）。
 *
 * 目标：贴合原画面的底色/极性（浅底深字或深底浅字），同时把最终目标色收敛到
 * 0.8 透明穿透窗口的“安全反解区间” [51,204]，保证逐像素亮度预补偿后成屏颜色
 * 与目标色一致、不出现原文残影。所有参与绘制的颜色（底、字、描边、边框）都必须
 * 落在该区间内。
 */
object ColorAdapt {
    const val SAFE_MIN = PrecompMath.SAFE_MIN
    const val SAFE_MAX = PrecompMath.SAFE_MAX

    /** 浅色面板：深字 + 近白描边（按底色亮度选择）。 */
    private const val DARK_TEXT = 0xFF343842.toInt()   // (52,56,66)
    private const val LIGHT_HALO = 0xFFCCCCCC.toInt()  // (204,204,204)
    /** 深色面板：浅字 + 深色描边。 */
    private const val LIGHT_TEXT = 0xFFC4C8CC.toInt()  // (196,200,204)
    private const val DARK_HALO = 0xFF33353D.toInt()   // (51,53,61)

    /** 高噪声背景回退：沿用原来的深墨卡片。 */
    val FALLBACK_DARK = Palette(
        bg = 0xFF333848.toInt(),
        text = LIGHT_TEXT,
        outline = DARK_HALO,
        border = 0xFF4C5266.toInt(),
        lightBg = false
    )

    data class Palette(
        val bg: Int,
        val text: Int,
        val outline: Int,
        val border: Int,
        val lightBg: Boolean
    )

    /** 背景采样杂乱（亮度标准差超过该值）时不再自适应，回退深墨卡片。 */
    const val BUSY_STD = 32f

    fun red(c: Int): Int = (c shr 16) and 0xFF
    fun green(c: Int): Int = (c shr 8) and 0xFF
    fun blue(c: Int): Int = c and 0xFF

    fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun lin(c: Int): Double {
        val s = c.coerceIn(0, 255) / 255.0
        return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }

    fun relativeLuminance(color: Int): Double =
        0.2126 * lin(red(color)) + 0.7152 * lin(green(color)) + 0.0722 * lin(blue(color))

    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val hi = max(la, lb)
        val lo = min(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** 两色按比例混合，并收敛到安全色域。 */
    fun mixSafe(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        fun ch(x: Int, y: Int): Int =
            (x + (y - x) * k).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
        return rgb(ch(red(a), red(b)), ch(green(a), green(b)), ch(blue(a), blue(b)))
    }

    /**
     * 依据采样到的原文周围底色生成安全色域内的面板配色。
     * 亮底 → 浅色面板 + 深字；暗底 → 深色面板 + 浅字；中间调选取更接近原亮度的极性，
     * 并保证文字与面板的 WCAG 对比度 ≥ 4.5。
     */
    fun palette(sample: Int, inkSample: Int? = null): Palette {
        val lum = relativeLuminance(sample)
        val light = lightCandidate(sample)
        val dark = darkCandidate(sample)
        val dLight = abs(relativeLuminance(light.bg) - lum)
        val dDark = abs(relativeLuminance(dark.bg) - lum)
        val pick = if (dLight <= dDark) light else dark
        val base = if (contrastRatio(pick.bg, pick.text) >= 4.5) pick else {
            // 极端中间调：沿原极性继续推离字色直到达标
            if (pick.lightBg) ensureContrastLight(pick) else ensureContrastDark(pick)
        }
        val derived = inkTextOr(base.bg, inkSample, base.lightBg) ?: return base
        return base.copy(text = derived)
    }

    /**
     * 用原画面采样到的墨色推导最终文字色：收敛到安全色域、保留色相，并保证与 [bg] 对比度 ≥ 4.5；
     * 墨色缺失、与底色极性不符或太接近底色时返回 null（调用方使用默认中性字色）。
     */
    fun inkTextOr(bg: Int, inkSample: Int?, lightBg: Boolean): Int? {
        if (inkSample == null) return null
        val lumBg = relativeLuminance(bg)
        val lumInk = relativeLuminance(inkSample)
        // 极性必须与面板一致：浅底用深墨、深底用浅墨，避免把高光/描边当墨色
        if (lightBg) {
            if (lumInk >= lumBg * 0.72) return null
        } else {
            if (lumInk <= lumBg * 1.25) return null
        }
        val raw = rgb(
            red(inkSample).coerceIn(SAFE_MIN, SAFE_MAX),
            green(inkSample).coerceIn(SAFE_MIN, SAFE_MAX),
            blue(inkSample).coerceIn(SAFE_MIN, SAFE_MAX)
        )
        val target = if (lightBg) DARK_TEXT else LIGHT_TEXT
        for (step in 0..8) {
            val cand = mixSafe(raw, target, step * 0.12f)
            if (contrastRatio(bg, cand) >= 4.5) return cand
        }
        return target
    }

    private fun lightCandidate(sample: Int): Palette {
        // 线性压入 [51,204] 保留色相；再保证足够亮以承载深字
        var r = 51 + red(sample) * 153 / 255
        var g = 51 + green(sample) * 153 / 255
        var b = 51 + blue(sample) * 153 / 255
        var bg = rgb(r, g, b)
        // 需要相对亮度 ≥ 0.34（对 #343842 对比度约 4.6）
        var guard = 0
        while (relativeLuminance(bg) < 0.34 && guard < 12) {
            r = (r + (204 - r) * 0.22f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            g = (g + (204 - g) * 0.22f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            b = (b + (204 - b) * 0.22f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            bg = rgb(r, g, b)
            guard++
        }
        val border = mixSafe(bg, DARK_TEXT, 0.16f)
        return Palette(bg = bg, text = DARK_TEXT, outline = LIGHT_HALO, border = border, lightBg = true)
    }

    private fun darkCandidate(sample: Int): Palette {
        // 压到 [51,84]：足够暗以承载浅字，又保留原底色倾向
        var r = 51 + red(sample) * 33 / 255
        var g = 51 + green(sample) * 33 / 255
        var b = 51 + blue(sample) * 33 / 255
        var bg = rgb(r, g, b)
        var guard = 0
        while (relativeLuminance(bg) > 0.09 && guard < 12) {
            r = (r + (51 - r) * 0.25f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            g = (g + (51 - g) * 0.25f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            b = (b + (51 - b) * 0.25f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            bg = rgb(r, g, b)
            guard++
        }
        val border = mixSafe(bg, LIGHT_TEXT, 0.22f)
        return Palette(bg = bg, text = LIGHT_TEXT, outline = DARK_HALO, border = border, lightBg = false)
    }

    private fun ensureContrastLight(p: Palette): Palette {
        var r = red(p.bg)
        var g = green(p.bg)
        var b = blue(p.bg)
        var guard = 0
        while (guard < 12 && contrastRatio(rgb(r, g, b), p.text) < 4.5) {
            r = (r + (204 - r) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            g = (g + (204 - g) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            b = (b + (204 - b) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            guard++
        }
        val bg = rgb(r, g, b)
        return p.copy(bg = bg, border = mixSafe(bg, DARK_TEXT, 0.16f))
    }

    private fun ensureContrastDark(p: Palette): Palette {
        var r = red(p.bg)
        var g = green(p.bg)
        var b = blue(p.bg)
        var guard = 0
        while (guard < 12 && contrastRatio(rgb(r, g, b), p.text) < 4.5) {
            r = (r + (51 - r) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            g = (g + (51 - g) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            b = (b + (51 - b) * 0.3f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
            guard++
        }
        val bg = rgb(r, g, b)
        return p.copy(bg = bg, border = mixSafe(bg, LIGHT_TEXT, 0.22f))
    }
}