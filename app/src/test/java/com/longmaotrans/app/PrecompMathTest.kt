package com.longmaotrans.app

import com.longmaotrans.app.overlay.PrecompMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrecompMathTest {
    @Test
    fun safeGamutIsReproducibleOverAnyUnderlyingPixel() {
        // 目标色通道在 [51,204] 时，对任意底层像素 0..255，预补偿后成屏误差 ≤1
        for (t in PrecompMath.SAFE_MIN..PrecompMath.SAFE_MAX) {
            for (f in 0..255) {
                val c = PrecompMath.encode(t, f)
                assertTrue("encoded out of range t=$t f=$f c=$c", c in 0..255)
                val shown = PrecompMath.composite(c, f)
                assertTrue("t=$t f=$f shown=$shown", kotlin.math.abs(shown - t) <= 1)
            }
        }
    }

    @Test
    fun outsideGamutClampsWithoutOverflow() {
        // 纯黑/纯白超出安全区：输出仍在 [0,255]，且越界方向被限制为 51/204
        for (f in 0..255) {
            val dark = PrecompMath.composite(PrecompMath.encode(0, f), f)
            assertTrue("dark=$dark", dark in 0..52)
            val light = PrecompMath.composite(PrecompMath.encode(255, f), f)
            assertTrue("light=$light", light in 203..255)
        }
        assertEquals(PrecompMath.SAFE_MIN, PrecompMath.clampTargetChannel(10))
        assertEquals(PrecompMath.SAFE_MAX, PrecompMath.clampTargetChannel(250))
    }

    @Test
    fun lightAndDarkPanelTargetsStayInSafeGamut() {
        val light = intArrayOf(200, 197, 191)
        val dark = intArrayOf(56, 58, 68)
        for (c in light + dark) {
            assertEquals(c, PrecompMath.clampTargetChannel(c))
        }
    }
}
