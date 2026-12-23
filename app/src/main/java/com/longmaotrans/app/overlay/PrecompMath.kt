package com.longmaotrans.app.overlay

/**
 * 0.8 透明穿透窗口的亮度预补偿数学（纯逻辑，可 JVM 单测）。
 *
 * 窗口成屏：显示 = 0.8×输出 + 0.2×底层帧 F（8bit 下 0.8≈204/255，0.2≈51/255）。
 * 反解：输出 = (目标×255 - 51×F) / 204。
 * 当目标通道限制在 [51, 204] 时，对任意 F∈[0,255] 输出都在 [0,255] 内，成屏可精确还原目标色。
 */
object PrecompMath {
    const val WINDOW_ALPHA = 0.8f
    const val SAFE_MIN = 51
    const val SAFE_MAX = 204
    private const val A = 204 // round(0.8 * 255)
    private const val LEAK = 51 // 255 - A

    /** 目标通道 T 与底层原始帧通道 F → 需要绘制到悬浮层的通道值 C。 */
    fun encode(targetChannel: Int, underlyingChannel: Int): Int {
        val t = targetChannel.coerceIn(0, 255)
        val f = underlyingChannel.coerceIn(0, 255)
        val num = t * 255 - LEAK * f
        if (num <= 0) return 0
        val c = (num + A / 2) / A
        return if (c > 255) 255 else c
    }

    /** 仅用于测试/校验：按 8bit alpha 合成模型计算成屏通道值。 */
    fun composite(encodedChannel: Int, underlyingChannel: Int): Int {
        val c = encodedChannel.coerceIn(0, 255)
        val f = underlyingChannel.coerceIn(0, 255)
        return (A * c + LEAK * f + 127) / 255
    }

    /**
     * 把一个任意目标色收敛到安全反解区间 [51,204]：超过上限的浅色整体压到 204，
     * 低于下限的深色抬到 51，避免出现无法消除的残影通道。
     */
    fun clampTargetChannel(v: Int): Int = v.coerceIn(SAFE_MIN, SAFE_MAX)
}
