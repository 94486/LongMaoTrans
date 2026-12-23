package com.longmaotrans.app

import com.longmaotrans.app.overlay.ColorAdapt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorAdaptTest {
    private fun assertSafe(c: Int) {
        assertTrue("R ${ColorAdapt.red(c)}", ColorAdapt.red(c) in ColorAdapt.SAFE_MIN..ColorAdapt.SAFE_MAX)
        assertTrue("G ${ColorAdapt.green(c)}", ColorAdapt.green(c) in ColorAdapt.SAFE_MIN..ColorAdapt.SAFE_MAX)
        assertTrue("B ${ColorAdapt.blue(c)}", ColorAdapt.blue(c) in ColorAdapt.SAFE_MIN..ColorAdapt.SAFE_MAX)
    }

    private fun assertPalette(p: ColorAdapt.Palette) {
        assertSafe(p.bg); assertSafe(p.text); assertSafe(p.outline); assertSafe(p.border)
        val ratio = ColorAdapt.contrastRatio(p.bg, p.text)
        assertTrue("contrast $ratio for bg=${Integer.toHexString(p.bg)} text=${Integer.toHexString(p.text)}", ratio >= 4.5)
    }

    @Test fun whiteBackgroundGetsLightPanelWithDarkText() {
        val p = ColorAdapt.palette(0xFFFFFF)
        assertTrue(p.lightBg)
        assertPalette(p)
        assertTrue(ColorAdapt.relativeLuminance(p.bg) > ColorAdapt.relativeLuminance(p.text))
        assertEquals(ColorAdapt.SAFE_MAX, ColorAdapt.red(p.bg))
    }

    @Test fun blackBackgroundGetsDarkPanelWithLightText() {
        val p = ColorAdapt.palette(0x000000)
        assertFalse(p.lightBg)
        assertPalette(p)
        assertTrue(ColorAdapt.relativeLuminance(p.text) > ColorAdapt.relativeLuminance(p.bg))
        assertEquals(ColorAdapt.SAFE_MIN, ColorAdapt.red(p.bg))
    }

    @Test fun darkGameDialogKeepsDarkPolarity() {
        val p = ColorAdapt.palette(0x1B2233) // 常见深蓝游戏对话框
        assertFalse(p.lightBg)
        assertPalette(p)
    }

    @Test fun lightPastelKeepsLightPolarity() {
        val p = ColorAdapt.palette(0xF3E9D2)
        assertTrue(p.lightBg)
        assertPalette(p)
    }

    @Test fun everySampleColorProducesReadableSafePalette() {
        var count = 0
        for (r in 0..255 step 17) {
            for (g in 0..255 step 17) {
                for (b in 0..255 step 17) {
                    val s = ColorAdapt.rgb(r, g, b)
                    val p = ColorAdapt.palette(s)
                    assertPalette(p)
                    count++
                }
            }
        }
        assertTrue(count > 3000)
    }

    @Test fun fallbackPaletteIsSafeAndReadable() {
        assertPalette(ColorAdapt.FALLBACK_DARK)
        assertFalse(ColorAdapt.FALLBACK_DARK.lightBg)
    }

    @Test fun mixSafeClampsToSafeRange() {
        val m = ColorAdapt.mixSafe(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f)
        assertSafe(m)
        val edge0 = ColorAdapt.mixSafe(0xFF000000.toInt(), 0xFF000000.toInt(), 0f)
        assertEquals(ColorAdapt.SAFE_MIN, ColorAdapt.red(edge0))
        val edge1 = ColorAdapt.mixSafe(0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt(), 1f)
        assertEquals(ColorAdapt.SAFE_MAX, ColorAdapt.red(edge1))
    }

    @Test fun darkInkSampleKeepsHueOnLightPanel() {
        val base = ColorAdapt.palette(0xFFFFFF)
        val p = ColorAdapt.palette(0xFFFFFF, 0x7A1C1C)
        assertPalette(p)
        assertTrue(p.lightBg)
        assertTrue("red=${ColorAdapt.red(p.text)} blue=${ColorAdapt.blue(p.text)}", ColorAdapt.red(p.text) > ColorAdapt.blue(p.text) + 10)
        assertTrue(p.text != base.text)
    }

    @Test fun lightInkSampleKeepsHueOnDarkPanel() {
        val base = ColorAdapt.palette(0x101010)
        val p = ColorAdapt.palette(0x101010, 0xE8C860)
        assertPalette(p)
        assertFalse(p.lightBg)
        assertTrue("red=${ColorAdapt.red(p.text)} blue=${ColorAdapt.blue(p.text)}", ColorAdapt.red(p.text) > ColorAdapt.blue(p.text) + 10)
        assertTrue(p.text != base.text)
    }

    @Test fun inkSampleCloseToBackgroundFallsBackToNeutralText() {
        val base = ColorAdapt.palette(0xFFFFFF)
        assertEquals(base.text, ColorAdapt.palette(0xFFFFFF, 0xF0F0F0).text)
        assertEquals(base.text, ColorAdapt.palette(0xFFFFFF, null).text)
    }

    @Test fun inkTextOrPreservesContrastForEveryBgSample() {
        for (bg in listOf(0xFFFFFF, 0xE8DCC0, 0x808080, 0x1B2233, 0x000000)) {
            val base = ColorAdapt.palette(bg)
            val ink = if (base.lightBg) 0x5A2E1E else 0xD8C070
            val derived = ColorAdapt.inkTextOr(base.bg, ink, base.lightBg) ?: base.text
            assertSafe(derived)
            assertTrue(ColorAdapt.contrastRatio(base.bg, derived) >= 4.5)
        }
    }
}