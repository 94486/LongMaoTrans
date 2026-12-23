package com.longmaotrans.app

import com.longmaotrans.app.engine.Languages
import com.longmaotrans.app.engine.VoxEnginePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxEnginePolicyTest {
    @Test
    fun evictsOnlyAfterIdleTimeout() {
        assertFalse(VoxEnginePolicy.shouldEvict(1000L, 1000L, inFlight = false))
        assertFalse(VoxEnginePolicy.shouldEvict(1000L, 1000L + 149_999L, inFlight = false))
        assertTrue(VoxEnginePolicy.shouldEvict(1000L, 1000L + 150_000L, inFlight = false))
        assertTrue(VoxEnginePolicy.shouldEvict(1000L, 1000L + 500_000L, inFlight = false))
    }

    @Test
    fun neverEvictsInFlightWorker() {
        assertFalse(VoxEnginePolicy.shouldEvict(0L, 10_000_000L, inFlight = true))
    }

    @Test
    fun disabledTimeoutNeverEvicts() {
        assertFalse(VoxEnginePolicy.shouldEvict(0L, 10_000_000L, inFlight = false, idleTimeoutMs = 0L))
        assertFalse(VoxEnginePolicy.shouldEvict(0L, 10_000_000L, inFlight = false, idleTimeoutMs = -1L))
    }

    @Test
    fun clockJumpBackwardDoesNotEvict() {
        assertFalse(VoxEnginePolicy.shouldEvict(1000L, 500L, inFlight = false))
    }

    @Test
    fun sameLanguageUsesVoxCodes() {
        assertTrue(Languages.isSameLanguage("zh-CN", "zh-CN"))
        assertTrue(Languages.isSameLanguage("zh-TW", "zh-TW"))
        assertTrue(Languages.isSameLanguage("en", "en"))
        assertFalse(Languages.isSameLanguage("zh-CN", "zh-TW"))
        assertFalse(Languages.isSameLanguage("ja", "zh-CN"))
        assertFalse(Languages.isSameLanguage("zh-CN", "en"))
    }
}
