package com.longmaotrans.app.pipeline

import android.graphics.RectF

/** 纯 Kotlin 矩形（流水线内部几何，不依赖 Android，便于 JVM 单元测试）。 */
data class BoxF(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val cx: Float get() = (left + right) * 0.5f
    val cy: Float get() = (top + bottom) * 0.5f
    fun toRectF(): RectF = RectF(left, top, right, bottom)
}

/** 一行 OCR 结果（坐标为对应处理空间的像素）。 */
data class OcrLine(
    val text: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val vertical: Boolean = false
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val cx: Float get() = (left + right) * 0.5f
    val cy: Float get() = (top + bottom) * 0.5f
    val area: Float get() = width * height
}

/** 一个翻译单元（段落 / 气泡）及其后的译结果。 */
data class TextUnit(
    val box: RectF,
    val eraseRects: List<RectF>,
    val lines: List<OcrLine>,
    val text: String,
    val bubble: Boolean = false,
    val vertical: Boolean = false
)

data class TranslatedUnit(
    val unit: TextUnit,
    val translation: String
)

/** 解码完成后交给悬浮层渲染的块（屏幕坐标）。 */
data class DisplayBlock(
    val rect: RectF,
    val eraseRects: List<RectF>,
    val text: String,
    val original: String,
    val bubble: Boolean = false,
    val vertical: Boolean = false,
    /** 原文各行/各列框（屏幕坐标），用于气泡内局部擦除原文、保留其余纸面纹理。 */
    val lineRects: List<RectF> = emptyList()
)

data class PipelineResult(
    val units: List<TextUnit>,
    val detectedSource: String,
    val allLines: List<OcrLine>,
    val elapsedMs: Long,
    val ocrWidth: Int,
    val ocrHeight: Int
)
