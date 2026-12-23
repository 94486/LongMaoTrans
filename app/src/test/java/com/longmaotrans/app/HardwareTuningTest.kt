package com.longmaotrans.app

import com.longmaotrans.app.engine.CpuTopology
import org.junit.Assert.assertEquals
import org.junit.Test

class HardwareTuningTest {
    @Test
    fun snapdragon8Gen3PicksSixThreads() {
        // 1×X4 3.30G + 3×A720 3.15G + 2×A720 2.96G + 2×A520 2.27G + 1×A520 2.0G
        val freqs = intArrayOf(3300000, 3150000, 3150000, 3150000, 2960000, 2960000, 2270000, 2270000, 2010000)
        assertEquals(6, CpuTopology.chooseThreads(freqs))
    }

    @Test
    fun dimensity9400PicksFourThreads() {
        // 1×X925 3.62G + 3×X4 3.30G + 4×A720 2.40G
        val freqs = intArrayOf(3620000, 3300000, 3300000, 3300000, 2400000, 2400000, 2400000, 2400000)
        assertEquals(4, CpuTopology.chooseThreads(freqs))
    }

    @Test
    fun snapdragon8Gen3TabletSixCorePicksFiveThreads() {
        // 实测 Lenovo TB710FU（SM8650 六核变种）：1×A520 2.27G + 4×A720 2.96G + 1×X4 3.30G
        val freqs = intArrayOf(2265600, 2956800, 2956800, 2956800, 2956800, 3302400)
        assertEquals(5, CpuTopology.chooseThreads(freqs))
        val summary = CpuTopology.summarize(freqs)
        assertEquals(6, summary.totalCores)
        assertEquals(5, summary.bigCores)
        assertEquals(5, summary.threads)
    }

    @Test
    fun fallbackAndClamp() {
        assertEquals(4, CpuTopology.chooseThreads(IntArray(0)))
        assertEquals(4, CpuTopology.chooseThreads(intArrayOf(100, 100)))
        assertEquals(6, CpuTopology.chooseThreads(intArrayOf(300, 300, 300, 300, 300, 300, 300, 300)))
    }

    @Test
    fun lowMemoryDeviceCapsSingleWorker() {
        assertEquals(1, CpuTopology.maxWorkers(7_500_000_000L))   // 8 GB 機型
        assertEquals(1, CpuTopology.maxWorkers(6_000_000_000L))
        assertEquals(2, CpuTopology.maxWorkers(11_500_000_000L))  // 12 GB
        assertEquals(2, CpuTopology.maxWorkers(15_000_000_000L))  // 16 GB
        assertEquals(2, CpuTopology.maxWorkers(0L))
    }
}
