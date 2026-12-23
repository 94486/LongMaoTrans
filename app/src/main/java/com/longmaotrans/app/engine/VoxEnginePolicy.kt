package com.longmaotrans.app.engine

/** worker 生命周期策略（纯逻辑，便于 JVM 单测）。 */
object VoxEnginePolicy {
    /** 空闲回收阈值：2.5 分钟 */
    const val IDLE_TIMEOUT_MS = 150_000L

    /** 回收扫描间隔：30 秒 */
    const val REAP_INTERVAL_MS = 30_000L

    fun shouldEvict(
        lastUsedMs: Long,
        nowMs: Long,
        inFlight: Boolean,
        idleTimeoutMs: Long = IDLE_TIMEOUT_MS
    ): Boolean {
        if (inFlight) return false
        if (idleTimeoutMs <= 0L) return false
        return nowMs - lastUsedMs >= idleTimeoutMs
    }
}
