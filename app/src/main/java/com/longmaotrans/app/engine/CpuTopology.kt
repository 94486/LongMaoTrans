package com.longmaotrans.app.engine

import java.io.File

/**
 * 轻量 CPU 拓扑判定（纯逻辑部分可单测）：
 * 以各核心最高频率判定大核（≥ 最高频的 78%），为 VoxNexus CLI 选择线程数：
 *  - 大核 ≤ 4：4 线程（如天玑 9400 的 1+3+4，A720 频率明显低于 X 系核心）；
 *  - 混合架构大核 > 4：使用大核数量（如骁龙 8 Gen 3 六核平板 1×X4 + 4×A720 + 1×A520 → 5 线程，留小核给系统）；
 *  - 全部核心均为大核：封顶 6 线程。
 * 低内存机型（≤ 8 GB）把翻译 worker 上限降为 1 个。
 */
object CpuTopology {
    fun chooseThreads(maxFreqKhz: IntArray): Int {
        if (maxFreqKhz.isEmpty()) return 4
        val max = maxFreqKhz.maxOrNull() ?: return 4
        if (max <= 0) return 4
        val total = maxFreqKhz.size
        val threshold = max * 0.78f
        val big = maxFreqKhz.count { it >= threshold }
        if (big <= 4) return 4
        return if (big >= total) 6 else minOf(6, big)
    }

    data class Summary(val totalCores: Int, val bigCores: Int, val threads: Int)

    fun summarize(maxFreqKhz: IntArray): Summary {
        if (maxFreqKhz.isEmpty()) return Summary(0, 0, 4)
        val max = maxFreqKhz.maxOrNull() ?: return Summary(maxFreqKhz.size, 0, 4)
        val big = if (max <= 0) 0 else maxFreqKhz.count { it >= max * 0.78f }
        return Summary(maxFreqKhz.size, big, chooseThreads(maxFreqKhz))
    }

    fun readCpuMaxFreqs(): IntArray {
        val counts = Runtime.getRuntime().availableProcessors()
        val out = ArrayList<Int>(counts)
        for (i in 0 until counts) {
            try {
                val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                if (f.isFile) {
                    val v = f.readText().trim().toIntOrNull()
                    if (v != null && v > 0) out.add(v)
                }
            } catch (_: Throwable) {
            }
        }
        return out.toIntArray()
    }

    fun recommendedThreads(): Int = chooseThreads(readCpuMaxFreqs())

    fun maxWorkers(totalMemBytes: Long): Int {
        return if (totalMemBytes in 1..8_000_000_000L) 1 else 2
    }
}
