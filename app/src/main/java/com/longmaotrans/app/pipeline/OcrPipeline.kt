package com.longmaotrans.app.pipeline

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import com.longmaotrans.app.capture.RectI
import com.longmaotrans.app.core.WorkMode
import com.longmaotrans.app.engine.Languages
import com.longmaotrans.app.engine.OcrEngine
import org.json.JSONObject
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 截屏 Bitmap → PP-OCR 识别 → 按工作模式分组（游戏：段落合并；漫画：分块原生分辨率识别 +
 * 竖排重识别/断列合并 + 局部注音过滤 + 气泡聚类 + 漫画阅读顺序）→ 屏幕坐标的翻译单元。
 */
object ScreenPipeline {
    data class Config(
        val mode: WorkMode,
        val maxSide: Int,
        val maxPixels: Int = 0
    )

    internal data class RawUnit(
        val box: BoxF,
        val eraseRects: List<BoxF>,
        val lines: List<OcrLine>,
        val text: String,
        val bubble: Boolean,
        val vertical: Boolean
    )

    @Throws(IOException::class)
    fun recognize(frame: Bitmap, roi: Rect, config: Config): PipelineResult {
        val t0 = SystemClock.uptimeMillis()
        val safeL = roi.left.coerceIn(0, frame.width - 1)
        val safeT = roi.top.coerceIn(0, frame.height - 1)
        val safeR = roi.right.coerceIn(safeL + 1, frame.width)
        val safeB = roi.bottom.coerceIn(safeT + 1, frame.height)
        val full = safeL == 0 && safeT == 0 && safeR == frame.width && safeB == frame.height
        val crop: Bitmap = if (full) frame else Bitmap.createBitmap(frame, safeL, safeT, safeR - safeL, safeB - safeT)
        return if (config.mode == WorkMode.MANGA) {
            recognizeManga(crop, crop !== frame, safeL, safeT, t0)
        } else {
            recognizeGame(crop, crop !== frame, safeL, safeT, config, t0)
        }
    }

    // ---------------- 游戏模式：整图缩放识别 + 段落合并 ----------------

    @Throws(IOException::class)
    private fun recognizeGame(crop: Bitmap, ownsCrop: Boolean, offsetX: Int, offsetY: Int, config: Config, t0: Long): PipelineResult {
        val cw = crop.width
        val ch = crop.height
        val maxDim = max(cw, ch)
        // 像素预算缩放：按面积而不是长边限制，避免细长手机屏（如 1280×2772）被过度缩小导致小字 OCR 变差
        val area = cw.toLong() * ch.toLong()
        val scale = (if (config.maxPixels > 0) {
            if (area > config.maxPixels) kotlin.math.sqrt(config.maxPixels.toDouble() / area).toFloat() else 1f
        } else {
            if (maxDim > config.maxSide) config.maxSide.toFloat() / maxDim else 1f
        }).coerceAtMost(1f)
        val ocrW = max(1, (cw * scale).toInt())
        val ocrH = max(1, (ch * scale).toInt())
        val ocrBmp: Bitmap = if (scale < 1f) Bitmap.createScaledBitmap(crop, ocrW, ocrH, true) else crop
        var delegated = false
        try {
            val pixels = IntArray(ocrW * ocrH)
            ocrBmp.getPixels(pixels, 0, ocrW, 0, 0, ocrW, ocrH)
            val rgb = toRgb(pixels)
            val json = OcrEngine.recognize(rgb, ocrW, ocrH)
            val parsed = ArrayList<OcrLine>()
            parseLines(json, 0f, 0f, parsed)
            val filtered = parsed.filter { isUsableLine(it) && !isStatusBarNoise(it, ocrH) }.toMutableList()
            if (parsed.size != filtered.size) {
                val kept = filtered.toSet()
                val dropped = parsed.filter { it !in kept }.joinToString(" | ") { "${it.text}(${"%.2f".format(it.confidence)})" }
                com.longmaotrans.app.core.AppLog.i("OCR raw=${parsed.size} kept=${filtered.size} dropped=$dropped")
            }
            filterRuby(filtered)
            retryLowConfidenceLines(ocrBmp, filtered)
            val mergedLines = mergeVerticalColumns(filtered)
            val verticalCount = mergedLines.count { isVerticalLine(it) }
            // 竖排为主的页面（漫画/竖排 UI）：整页缩小 OCR 容易漏掉小字，改用原生分辨率分块 OCR 保证覆盖
            if (scale < 1f && verticalCount >= 4 && verticalCount * 2 >= mergedLines.size) {
                com.longmaotrans.app.core.AppLog.i("vertical-heavy screen -> native tile OCR")
                if (ocrBmp !== crop && !ocrBmp.isRecycled) ocrBmp.recycle()
                delegated = true
                val invScale = 1f / scale
                val coverLines = mergedLines.map {
                    it.copy(left = it.left * invScale, top = it.top * invScale, right = it.right * invScale, bottom = it.bottom * invScale)
                }
                return recognizeManga(crop, ownsCrop, offsetX, offsetY, t0, coverLines)
            }
            val medH = medianHeight(mergedLines)
            val rawUnits = if (mergedLines.isEmpty()) emptyList() else groupGame(mergedLines, medH)
            val scaleBack = 1f / scale
            val units = rawUnits.map { mapUnit(it, offsetX.toFloat(), offsetY.toFloat(), scaleBack) }
            val elapsed = SystemClock.uptimeMillis() - t0
            return PipelineResult(
                units = units,
                detectedSource = Languages.detect(units.joinToString("\n") { it.text }),
                allLines = mergedLines,
                elapsedMs = elapsed,
                ocrWidth = ocrW,
                ocrHeight = ocrH
            )
        } finally {
            if (!delegated) {
                if (ocrBmp !== crop && !ocrBmp.isRecycled) ocrBmp.recycle()
                if (ownsCrop && !crop.isRecycled) crop.recycle()
            }
        }
    }

    // ---------------- 漫画模式：分块原生分辨率识别 + 竖排/注音 ----------------

    @Throws(IOException::class)
    private fun recognizeManga(
        crop: Bitmap,
        ownsCrop: Boolean,
        offsetX: Int,
        offsetY: Int,
        t0: Long,
        externalFullLines: List<OcrLine>? = null
    ): PipelineResult {
        val cw = crop.width
        val ch = crop.height
        val maxDim = max(cw, ch)
        // 小区域放大 1.5 倍让小字更容易被检测；大区域保持原生分辨率（不缩小）
        val scale = if (maxDim <= 800) 1.5f else 1f
        val baseW = max(1, (cw * scale).toInt())
        val baseH = max(1, (ch * scale).toInt())
        val base: Bitmap = if (scale != 1f) Bitmap.createScaledBitmap(crop, baseW, baseH, true) else crop
        try {
            val pixels = IntArray(baseW * baseH)
            base.getPixels(pixels, 0, baseW, 0, 0, baseW, baseH)
            val baseRgbLazy = lazy { toRgb(pixels) }

            // 1. 分块识别（块间大重叠，保证大多数竖排列完整落在某一块内）；
            //    窄屏手机（页面像素少、小字更小）先把每块放大 1.5× 再识别，显著改善小字/竖排准确率
            val tiles = buildTiles(baseW, baseH)
            val rawLines = ArrayList<OcrLine>()
            val tileUp = if (baseW <= 1440) 1.5f else 1f
            for (tr in tiles) {
                if (tileUp > 1f) {
                    val upW = max(1, (tr.width * tileUp).toInt())
                    val upH = max(1, (tr.height * tileUp).toInt())
                    var cropBmp: Bitmap? = null
                    var scaledBmp: Bitmap? = null
                    try {
                        cropBmp = Bitmap.createBitmap(base, tr.left, tr.top, tr.width, tr.height)
                        scaledBmp = Bitmap.createScaledBitmap(cropBmp, upW, upH, true)
                        val upPixels = IntArray(upW * upH)
                        scaledBmp.getPixels(upPixels, 0, upW, 0, 0, upW, upH)
                        val json = OcrEngine.recognize(toRgb(upPixels), upW, upH)
                        parseLines(json, tr.left.toFloat(), tr.top.toFloat(), rawLines, 1f / tileUp)
                    } finally {
                        try { scaledBmp?.recycle() } catch (_: Throwable) {}
                        try { cropBmp?.recycle() } catch (_: Throwable) {}
                    }
                } else {
                    val isWhole = tr.left == 0 && tr.top == 0 && tr.width == baseW && tr.height == baseH
                    // 直接从整页像素切片构建该块的 RGB，避免每块再拷贝 Bitmap 与中间 IntArray
                    val tileRgb = if (isWhole) baseRgbLazy.value
                    else toRgbRegion(pixels, baseW, tr.left, tr.top, tr.width, tr.height)
                    val json = OcrEngine.recognize(tileRgb, tr.width, tr.height)
                    parseLines(json, tr.left.toFloat(), tr.top.toFloat(), rawLines)
                }
            }
            // 2. 先合并分块重复框；再用整页缩放 OCR 补漏：仅补充未覆盖区域，或用含汉字的读法
            //    替换同位置的纯假名误读（避免重复框并集把注音框撑大，同时补齐分块边界漏检）
            val tileMerged = mergeTiledLines(rawLines)
            val fullLines = if (externalFullLines != null) {
                val cs = baseW.toFloat() / cw
                if (cs == 1f) externalFullLines
                else externalFullLines.map {
                    OcrLine(it.text, it.confidence, it.left * cs, it.top * cs, it.right * cs, it.bottom * cs, it.vertical)
                }
            } else {
                val coverPixels = if (baseW <= 1440) {
                    minOf(baseW.toLong() * baseH.toLong(), 3_800_000L).toInt()
                } else {
                    2_600_000
                }
                recognizeFullPageScaled(base, coverPixels)
            }
            val extras = ArrayList<OcrLine>()
            for (fl in fullLines) {
                var bestRatio = 0f
                var best: OcrLine? = null
                for (o in tileMerged) {
                    val inter = overlapArea(o, fl)
                    if (inter <= 0f) continue
                    val ratio = inter / min(o.width * o.height, fl.width * fl.height).coerceAtLeast(1f)
                    if (ratio > bestRatio) {
                        bestRatio = ratio
                        best = o
                    }
                }
                val missing = best == null || bestRatio < 0.35f
                val kanaFix = best != null && bestRatio >= 0.35f &&
                    isKanaOnly(best.text) && containsKanji(fl.text) && fl.text.length >= best.text.length - 1
                if (missing || kanaFix) extras.add(fl)
            }
            val mergedTiles = if (extras.isEmpty()) tileMerged else mergeTiledLines(tileMerged + extras)
            if (mergedTiles.size > 1) mergeHorizontalRowFragments(base, mergedTiles) { fullLines }

            // 3. 先过滤明显噪点（单字保留，交给竖排重识别修正后再判定）并做竖排重识别
            val pre = mergedTiles.filter {
                it.confidence >= 0.45f && isMeaningful(it.text) && !isObviousNoise(it.text)
            }.toMutableList()
            if (pre.isNotEmpty()) {
                rerunVertical({ baseRgbLazy.value }, baseW, baseH, pre)
            }
            val beforeRuby = pre.toList()
            filterRuby(pre)
            val droppedRuby = beforeRuby.filter { b -> pre.none { it === b } }
            // 4. 合并同一竖排列被切断的上下段，过滤低质量行并去除分块重复的片段文本
            val finalLines = mergeVerticalColumns(pre)
                .filter { isUsableLine(it) && !isStatusBarNoise(it, baseH) }
                .toMutableList()
            dedupeTextContained(finalLines)
            val glyphMed = medianGlyphSize(finalLines)

            // 5. 气泡聚类 + 漫画阅读顺序
            val rawUnits = if (finalLines.isEmpty()) emptyList() else groupManga(finalLines, glyphMed, droppedRuby)
            val scaleBack = 1f / scale
            val units = rawUnits.map { mapUnit(it, offsetX.toFloat(), offsetY.toFloat(), scaleBack) }
            val elapsed = SystemClock.uptimeMillis() - t0
            return PipelineResult(
                units = units,
                detectedSource = Languages.detect(units.joinToString("\n") { it.text }),
                allLines = finalLines,
                elapsedMs = elapsed,
                ocrWidth = baseW,
                ocrHeight = baseH
            )
        } finally {
            if (base !== crop) base.recycle()
            if (ownsCrop) crop.recycle()
        }
    }

    private fun mapUnit(u: RawUnit, offsetX: Float, offsetY: Float, scaleBack: Float): TextUnit {
        fun mapBox(r: BoxF): RectF = RectF(
            offsetX + r.left * scaleBack,
            offsetY + r.top * scaleBack,
            offsetX + r.right * scaleBack,
            offsetY + r.bottom * scaleBack
        )
        return TextUnit(
            box = mapBox(u.box),
            eraseRects = u.eraseRects.map { mapBox(it) },
            lines = u.lines,
            text = u.text,
            bubble = u.bubble,
            vertical = u.vertical
        )
    }

    private fun parseLines(json: String, offX: Float, offY: Float, out: MutableList<OcrLine>, scale: Float = 1f) {
        val root = JSONObject(json)
        if (!root.optBoolean("ok", false)) {
            val err = root.optString("error", "OCR 识别失败")
            if (err.isNotEmpty()) throw IOException(err)
            return
        }
        val arr = root.optJSONArray("lines") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = cleanOcrText(o.optString("text"))
            if (text.isEmpty()) continue
            val x = o.optDouble("x", 0.0).toFloat() * scale + offX
            val y = o.optDouble("y", 0.0).toFloat() * scale + offY
            val w = o.optDouble("w", 0.0).toFloat() * scale
            val h = o.optDouble("h", 0.0).toFloat() * scale
            if (w <= 1f || h <= 1f) continue
            out.add(OcrLine(text, o.optDouble("confidence", 0.0).toFloat(), x, y, x + w, y + h))
        }
    }

    // ---------------- 分块 ----------------

    internal fun buildTiles(w: Int, h: Int): List<RectI> {
        // 大块 + 25% 重叠 + 均匀分布起点：3200×2000 整页约 6 块；块内保持原生分辨率，
        // 漏检由整页 1920 补充 OCR 兜底。
        val tileW = min(w, 1280)
        val tileH = min(h, 1150)
        val xs = tileStarts(w, tileW, (tileW * 0.25f).toInt())
        val ys = tileStarts(h, tileH, (tileH * 0.25f).toInt())
        val out = ArrayList<RectI>(xs.size * ys.size)
        for (y in ys) {
            for (x in xs) {
                out.add(RectI(x, y, min(w, x + tileW), min(h, y + tileH)))
            }
        }
        return out
    }

    internal fun tileStarts(length: Int, tile: Int, overlap: Int): List<Int> {
        if (length <= tile) return listOf(0)
        val effectiveTile = min(tile, length)
        val step = (effectiveTile - overlap).coerceAtLeast(effectiveTile / 3)
        val maxStart = length - effectiveTile
        val count = (maxStart + step - 1) / step + 1
        if (count <= 1) return listOf(0)
        // 均匀分布起点，避免尾部出现几乎完全重叠的多余块
        return (0 until count).map { i -> (maxStart.toLong() * i / (count - 1)).toInt() }
    }

    /** 去掉相邻分块重叠区域里的重复识别结果，保留置信度更高的一条。 */
    internal fun mergeTiledLines(lines: List<OcrLine>): MutableList<OcrLine> {
        if (lines.size <= 1) return lines.toMutableList()
        val sorted = lines.sortedByDescending { it.confidence }
        val out = ArrayList<OcrLine>(sorted.size)
        for (line in sorted) {
            var dupIdx = -1
            for (i in out.indices) {
                val o = out[i]
                val inter = overlapArea(o, line)
                if (inter <= 0f) continue
                val minArea = min(o.width * o.height, line.width * line.height).coerceAtLeast(1f)
                if (inter / minArea >= 0.55f) {
                    dupIdx = i
                    break
                }
            }
            if (dupIdx < 0) {
                out.add(line)
                continue
            }
            // 重叠视为同一行：文本更长者胜出（避免分块边缘截断的短结果覆盖完整结果），并合并外接框
            val o = out[dupIdx]
            val ul = min(o.left, line.left)
            val ut = min(o.top, line.top)
            val ur = max(o.right, line.right)
            val ub = max(o.bottom, line.bottom)
            val pickLine = when {
                line.text.length != o.text.length -> line.text.length > o.text.length
                containsKanji(line.text) != containsKanji(o.text) -> containsKanji(line.text)
                else -> line.confidence >= o.confidence
            }
            val win = if (pickLine) line else o
            out[dupIdx] = OcrLine(win.text, win.confidence, ul, ut, ur, ub, line.vertical || o.vertical)
        }
        return out
    }

    private fun overlapArea(a: OcrLine, b: OcrLine): Float {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val btm = min(a.bottom, b.bottom)
        if (r <= l || btm <= t) return 0f
        return (r - l) * (btm - t)
    }

    // ---------------- 竖排（漫画）重识别与断列合并 ----------------

    /**
     * 分块识别会把横跨块边界的横向长行切成多段（各块识别出的文本都缺一截且互相重叠）。
     * 将同一视觉行且横向重叠的横排片段聚成一簇：优先用整页缩放 OCR 的完整行替换，
     * 没有再尝试对并集框单行重识别，最后才保留最佳片段，避免把残缺片段重复拼成一句。
     */
    private fun mergeHorizontalRowFragments(
        base: Bitmap,
        lines: MutableList<OcrLine>,
        fullLinesProvider: () -> List<OcrLine>
    ) {
        val n = lines.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }
        for (i in 0 until n) {
            val a = lines[i]
            if (isVerticalLine(a)) continue
            for (j in i + 1 until n) {
                val b = lines[j]
                if (isVerticalLine(b)) continue
                val hMin = min(a.height, b.height).coerceAtLeast(1f)
                val hMax = max(a.height, b.height)
                if (hMax > hMin * 2.0f) continue
                val ovY = min(a.bottom, b.bottom) - max(a.top, b.top)
                if (ovY < hMin * 0.5f) continue
                val wMin = min(a.width, b.width).coerceAtLeast(1f)
                val ovX = min(a.right, b.right) - max(a.left, b.left)
                if (ovX >= wMin * 0.15f) union(i, j)
            }
        }
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) groups.getOrPut(find(i)) { ArrayList() }.add(i)
        val clusters = groups.values.filter { it.size >= 2 }
        if (clusters.isEmpty()) return
        val fullLines by lazy { fullLinesProvider() }
        val removeIdx = HashSet<Int>()
        val toAdd = ArrayList<OcrLine>()
        for (grp in clusters) {
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var r = -Float.MAX_VALUE
            var b = -Float.MAX_VALUE
            for (idx in grp) {
                val g = lines[idx]
                l = min(l, g.left)
                t = min(t, g.top)
                r = max(r, g.right)
                b = max(b, g.bottom)
            }
            // 整页缩放 OCR 中与并集框同位置、横向覆盖过半的横排整行
            val fullMatch = fullLines
                .filter { fl ->
                    !isVerticalLine(fl) &&
                        (min(fl.right, r) - max(fl.left, l)) >= (r - l) * 0.45f &&
                        (min(fl.bottom, b) - max(fl.top, t)) >= min(fl.height, b - t) * 0.4f
                }
                .maxByOrNull { score(it) }
            var best: OcrLine? = fullMatch
            if (best == null) best = recognizeScaledCropLine(base, BoxF(l, t, r, b))
            if (best == null) best = grp.map { lines[it] }.maxByOrNull { score(it) }
            for (idx in grp) removeIdx.add(idx)
            if (best != null) toAdd.add(best)
        }
        if (removeIdx.isEmpty()) return
        val result = ArrayList<OcrLine>(lines.size)
        for (i in lines.indices) if (!removeIdx.contains(i)) result.add(lines[i])
        result.addAll(toAdd)
        lines.clear()
        lines.addAll(result)
    }

    /** 整页按像素预算缩放识别（横竖屏等效），坐标映射回 base 像素空间；用于漏检补充覆盖与横向长行回并。 */
    private fun recognizeFullPageScaled(base: Bitmap, maxPixels: Int = 2_600_000): List<OcrLine> {
        val w = base.width
        val h = base.height
        val area = w.toLong() * h.toLong()
        val scale = if (area > maxPixels) kotlin.math.sqrt(maxPixels.toDouble() / area).toFloat() else 1f
        val ow = max(1, (w * scale).toInt())
        val oh = max(1, (h * scale).toInt())
        var scaled: Bitmap? = null
        try {
            val src = if (scale < 1f) {
                scaled = Bitmap.createScaledBitmap(base, ow, oh, true)
                scaled
            } else base
            val px = IntArray(ow * oh)
            src.getPixels(px, 0, ow, 0, 0, ow, oh)
            val json = OcrEngine.recognize(toRgb(px), ow, oh)
            val parsed = ArrayList<OcrLine>()
            parseLines(json, 0f, 0f, parsed)
            val inv = 1f / scale
            return parsed
                .filter { it.confidence >= 0.4f && isMeaningful(it.text) }
                .map {
                    OcrLine(
                        it.text, it.confidence,
                        it.left * inv, it.top * inv, it.right * inv, it.bottom * inv,
                        vertical = false
                    )
                }
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            if (scaled != null && scaled !== base) {
                try {
                    scaled.recycle()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** 裁剪任意并集框（必要时缩放到最长边 ≤1600）单独识别一行，坐标映射回原图。 */
    private fun recognizeScaledCropLine(base: Bitmap, box: BoxF): OcrLine? {
        val pad = 8
        val l = (box.left.toInt() - pad).coerceIn(0, base.width - 1)
        val t = (box.top.toInt() - pad).coerceIn(0, base.height - 1)
        val r = (box.right.toInt() + pad).coerceIn(l + 1, base.width)
        val b = (box.bottom.toInt() + pad).coerceIn(t + 1, base.height)
        val cw = r - l
        val ch = b - t
        if (cw < 12 || ch < 8) return null
        val maxSide = 1600
        val scale = if (max(cw, ch) > maxSide) maxSide.toFloat() / max(cw, ch) else 1f
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            crop = Bitmap.createBitmap(base, l, t, cw, ch)
            val src = if (scale < 1f) {
                scaled = Bitmap.createScaledBitmap(
                    crop, max(1, (cw * scale).toInt()), max(1, (ch * scale).toInt()), true
                )
                scaled
            } else crop
            val w = src.width
            val h = src.height
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            val res = JSONObject(OcrEngine.recognize(toRgb(px), w, h))
            if (!res.optBoolean("ok", false)) return null
            val arr = res.optJSONArray("lines") ?: return null
            val inv = 1f / scale
            var best: OcrLine? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text").trim()
                if (text.isEmpty() || !isMeaningful(text)) continue
                val conf = o.optDouble("confidence", 0.0).toFloat()
                val x = o.optDouble("x", 0.0).toFloat()
                val y = o.optDouble("y", 0.0).toFloat()
                val ww = o.optDouble("w", 0.0).toFloat()
                val hh = o.optDouble("h", 0.0).toFloat()
                if (ww <= 1f || hh <= 1f) continue
                val cand = OcrLine(
                    text, conf,
                    l + x * inv, t + y * inv,
                    l + (x + ww) * inv, t + (y + hh) * inv,
                    vertical = false
                )
                if (best == null || score(cand) > score(best)) best = cand
            }
            return best
        } catch (_: Throwable) {
            return null
        } finally {
            if (scaled != null && scaled !== crop) {
                try {
                    scaled.recycle()
                } catch (_: Throwable) {
                }
            }
            try {
                crop?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 低置信度横排行放大重识别：小字/低对比度文本在整页缩放后容易识别不全，
     * 裁剪行框放大（行高约 40px）再识别一次，仅当候选明显更优时替换文本与置信度。
     * 限制最多 8 行且额外耗时 ≤650ms，避免拖慢整屏延迟。
     */
    private fun retryLowConfidenceLines(base: Bitmap, lines: MutableList<OcrLine>) {
        if (lines.isEmpty() || base.isRecycled) return
        val start = SystemClock.uptimeMillis()
        val idxs = ArrayList<Int>()
        for (i in lines.indices) {
            val l = lines[i]
            if (l.confidence >= 0.82f || isVerticalLine(l)) continue
            if (l.width < 10f || l.height < 6f) continue
            idxs.add(i)
        }
        if (idxs.isEmpty()) return
        idxs.sortBy { lines[it].confidence }
        var done = 0
        for (idx in idxs) {
            if (done >= 8 || SystemClock.uptimeMillis() - start > 650L) break
            val line = lines[idx]
            val cand = recognizeUpscaledLine(base, line) ?: continue
            done++
            if (betterOcrCandidate(line.text, line.confidence, cand.text, cand.confidence)) {
                com.longmaotrans.app.core.AppLog.i(
                    "OCR retry: '${line.text}'(${"%.2f".format(line.confidence)}) -> " +
                        "'${cand.text}'(${"%.2f".format(cand.confidence)})"
                )
                lines[idx] = line.copy(text = cand.text, confidence = cand.confidence)
            }
        }
    }

    private fun recognizeUpscaledLine(base: Bitmap, line: OcrLine): OcrLine? {
        val lineH = max(6f, line.height)
        val padX = max(2, (lineH * 0.16f).toInt())
        val padY = max(2, (lineH * 0.22f).toInt())
        val l = (floor(line.left).toInt() - padX).coerceIn(0, base.width - 1)
        val t = (floor(line.top).toInt() - padY).coerceIn(0, base.height - 1)
        val r = (ceil(line.right).toInt() + padX).coerceIn(l + 1, base.width)
        val b = (ceil(line.bottom).toInt() + padY).coerceIn(t + 1, base.height)
        val cw = r - l
        val ch = b - t
        if (cw < 8 || ch < 8) return null
        var scale = (40f / lineH).coerceIn(1.5f, 3f)
        val maxOut = 900
        val maxSide = max(cw, ch)
        if (maxSide * scale > maxOut) scale = maxOut.toFloat() / maxSide
        if (scale < 1.2f) return null
        val outW = max(8, (cw * scale).toInt())
        val outH = max(8, (ch * scale).toInt())
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            crop = Bitmap.createBitmap(base, l, t, cw, ch)
            scaled = Bitmap.createScaledBitmap(crop, outW, outH, true)
            val px = IntArray(outW * outH)
            scaled.getPixels(px, 0, outW, 0, 0, outW, outH)
            val json = OcrEngine.recognize(toRgb(px), outW, outH)
            val cands = ArrayList<OcrLine>()
            parseLines(json, 0f, 0f, cands)
            var best: OcrLine? = null
            for (c in cands) {
                if (!isMeaningful(c.text)) continue
                if (best == null || score(c) > score(best)) best = c
            }
            return best
        } catch (_: Throwable) {
            return null
        } finally {
            if (scaled != null && scaled !== crop) {
                try {
                    scaled.recycle()
                } catch (_: Throwable) {
                }
            }
            try {
                crop?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 放大重识别候选是否优于原行：置信度明显更高直接采用；置信度相近时偏好更完整的长文本；
     * 原置信度很低而新候选高置信且长度不缩水也采用。
     */
    internal fun betterOcrCandidate(oldText: String, oldConf: Float, newText: String, newConf: Float): Boolean {
        val ot = oldText.trim()
        val nt = newText.trim()
        if (nt.isEmpty() || !isMeaningful(nt)) return false
        if (nt == ot) return newConf > oldConf + 0.03f
        if (newConf > oldConf + 0.05f) return true
        if (newConf >= 0.55f && newConf >= oldConf - 0.06f && nt.length > ot.length) return true
        if (newConf >= 0.80f && oldConf < 0.55f && nt.length >= ot.length && nt.length <= ot.length + 4) return true
        return false
    }

    private fun rerunVertical(rgbProvider: () -> ByteArray, w: Int, h: Int, lines: MutableList<OcrLine>) {
        var rgb: ByteArray? = null
        val tallWidths = lines.filter { it.height > it.width * 1.25f && it.height > 24f && it.width >= 4f }
            .map { it.width }.sorted()
        val medianColW = if (tallWidths.isEmpty()) 0f else tallWidths[tallWidths.size / 2]
        for (i in lines.indices) {
            val line = lines[i]
            val tall = line.height > line.width * 1.25f && line.height > 24f && line.width >= 4f
            if (!tall) continue
            var updated = line.copy(vertical = true)
            // 明显宽于普通竖列且读到纯假名：常是把主文字列与旁注假名一起裁入（如「承知!!」被读成「しょうち」）
            val wideKana = isKanaOnly(line.text) && medianColW > 0f &&
                line.width > medianColW * 1.5f && line.width > line.height * 0.32f
            val suspicious = line.text.length <= 1 || hasRepeatedNoise(line.text) || wideKana
            // 高置信度且文本正常的竖排结果直接信任；其余统一裁剪旋转重识别取更优者
            if (line.confidence < 0.92f || suspicious) {
                val arr = rgb ?: rgbProvider().also { rgb = it }
                var bestText = line.text
                var bestConf = line.confidence
                fun consider(cand: OcrLine?) {
                    if (cand == null || cand.text.isBlank()) return
                    val curKana = isKanaOnly(bestText)
                    val newKana = isKanaOnly(cand.text)
                    val better = when {
                        curKana && !newKana ->
                            containsKanji(cand.text) && cand.confidence >= 0.55f && cand.confidence >= bestConf - 0.45f
                        !curKana && newKana -> false
                        else ->
                            cand.confidence > bestConf + 0.03f ||
                                (cand.confidence >= 0.62f && cand.text.length > bestText.length && cand.confidence >= bestConf - 0.12f)
                    }
                    if (better) {
                        bestText = cand.text
                        bestConf = cand.confidence
                    }
                }
                consider(recognizeRotatedCrop(arr, w, h, line))
                if (wideKana) {
                    // 主文字列在左、假名注音在右：裁左侧保持原方向（不旋转字形）再识别，避免只读到注音
                    val l0 = (line.left.toInt() - 2).coerceIn(0, w - 1)
                    val t0 = (line.top.toInt() - max(2, (line.height * 0.03f).toInt())).coerceIn(0, h - 1)
                    val b0 = (line.bottom.toInt() + max(2, (line.height * 0.03f).toInt())).coerceIn(t0 + 1, h)
                    for (frac in floatArrayOf(0.88f, 0.78f, 0.68f, 0.58f, 0.48f)) {
                        val r0 = (line.left + line.width * frac).toInt().coerceIn(l0 + 4, w)
                        consider(recognizeUprightCrop(arr, w, h, l0, t0, r0, b0))
                    }
                }
                if (bestText != line.text) {
                    com.longmaotrans.app.core.AppLog.i("wideKana: '${line.text}' -> '$bestText'(${String.format("%.2f", bestConf)})")
                    updated = line.copy(text = bestText, confidence = bestConf, vertical = true)
                }
            }
            lines[i] = updated
        }
    }

    private fun hasRepeatedNoise(text: String): Boolean {
        var rep = 1
        var maxRep = 1
        for (i in 1 until text.length) {
            if (text[i] == text[i - 1] && !text[i].isWhitespace()) {
                rep++
                if (rep > maxRep) maxRep = rep
            } else {
                rep = 1
            }
        }
        return maxRep >= 4
    }

    /** 裁剪原方向子图重新整块识别（适合从合并框里单独裁出主文字竖列，不旋转字形）。 */
    private fun recognizeUprightCrop(rgb: ByteArray, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): OcrLine? {
        val cw = r - l
        val ch = b - t
        if (cw < 8 || ch < 12 || cw.toLong() * ch > 4_000_000L) return null
        val out = ByteArray(cw * ch * 3)
        for (y in 0 until ch) {
            val si = ((t + y) * w + l) * 3
            System.arraycopy(rgb, si, out, y * cw * 3, cw * 3)
        }
        return try {
            val res = JSONObject(OcrEngine.recognize(out, cw, ch))
            if (!res.optBoolean("ok", false)) return null
            val arr = res.optJSONArray("lines") ?: return null
            var best: OcrLine? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text").trim()
                if (text.isEmpty() || !isMeaningful(text)) continue
                val conf = o.optDouble("confidence", 0.0).toFloat()
                val cand = OcrLine(text, conf, 0f, 0f, 1f, 1f)
                if (best == null || score(cand) > score(best)) best = cand
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    /** 裁出竖排文本列，逆时针旋转 90° 成横条（与 PP-OCR 竖排识别一致）后重新识别。 */
    private fun recognizeRotatedCrop(rgb: ByteArray, w: Int, h: Int, line: OcrLine): OcrLine? {
        val padX = max(3, (line.width * 0.14f).toInt())
        val padY = max(2, (line.height * 0.04f).toInt())
        val l = (line.left.toInt() - padX).coerceIn(0, w - 1)
        val t = (line.top.toInt() - padY).coerceIn(0, h - 1)
        val r = (line.right.toInt() + padX).coerceIn(l + 1, w)
        val b = (line.bottom.toInt() + padY).coerceIn(t + 1, h)
        return recognizeRotatedRect(rgb, w, h, l, t, r, b)
    }

    private fun recognizeRotatedRect(rgb: ByteArray, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): OcrLine? {
        val cw = r - l
        val ch = b - t
        if (cw < 4 || ch < 8) return null
        val k = max(1, (28 + cw - 1) / cw)
        val rw = ch * k
        val rh = cw * k
        if (rw.toLong() * rh > 4_000_000L) return null
        val out = ByteArray(rw * rh * 3)
        for (yp in 0 until rh) {
            val y = yp / k
            val u = cw - 1 - y
            val sx = l + u
            for (xp in 0 until rw) {
                val v = xp / k
                val si = ((t + v) * w + sx) * 3
                val di = (yp * rw + xp) * 3
                out[di] = rgb[si]
                out[di + 1] = rgb[si + 1]
                out[di + 2] = rgb[si + 2]
            }
        }
        return try {
            val res = JSONObject(OcrEngine.recognize(out, rw, rh))
            if (!res.optBoolean("ok", false)) return null
            val arr = res.optJSONArray("lines") ?: return null
            var best: OcrLine? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val text = o.optString("text").trim()
                if (text.isEmpty() || !isMeaningful(text)) continue
                val conf = o.optDouble("confidence", 0.0).toFloat()
                val cand = OcrLine(text, conf, 0f, 0f, 1f, 1f)
                if (best == null || score(cand) > score(best)) best = cand
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    private fun score(line: OcrLine): Float = line.confidence + min(line.text.length, 12) * 0.004f

    /**
     * 去除分块重叠导致的重复文本片段：两个行框大幅重叠且一个文本是另一个的子串（如
     * 整列「ちょっと待って」与裁切残片「よっと待って」）时只保留完整/更高置信度的一条。
     */
    internal fun dedupeTextContained(lines: MutableList<OcrLine>) {
        if (lines.size < 2) return
        val drop = BooleanArray(lines.size)
        fun norm(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                if (!c.isLetterOrDigit()) continue
                val folded = when (c) {
                    'ぁ' -> 'あ'; 'ぃ' -> 'い'; 'ぅ' -> 'う'; 'ぇ' -> 'え'; 'ぉ' -> 'お'
                    'っ' -> 'つ'; 'ゃ' -> 'や'; 'ゅ' -> 'ゆ'; 'ょ' -> 'よ'; 'ゎ' -> 'わ'
                    'ァ' -> 'ア'; 'ィ' -> 'イ'; 'ゥ' -> 'ウ'; 'ェ' -> 'エ'; 'ォ' -> 'オ'
                    'ッ' -> 'ツ'; 'ャ' -> 'ヤ'; 'ュ' -> 'ユ'; 'ョ' -> 'ヨ'; 'ヮ' -> 'ワ'
                    else -> c.lowercaseChar()
                }
                sb.append(folded)
            }
            return sb.toString()
        }
        val norms = Array(lines.size) { norm(lines[it].text) }
        for (i in lines.indices) {
            if (drop[i]) continue
            val a = lines[i]
            val na = norms[i]
            if (na.isEmpty()) continue
            for (j in i + 1 until lines.size) {
                if (drop[j]) continue
                val b = lines[j]
                val nb = norms[j]
                if (nb.isEmpty()) continue
                val ox = min(a.right, b.right) - max(a.left, b.left)
                val oy = min(a.bottom, b.bottom) - max(a.top, b.top)
                if (ox < min(a.width, b.width) * 0.5f || oy < min(a.height, b.height) * 0.5f) continue
                if (na.length > nb.length && na.contains(nb)) {
                    drop[j] = true
                } else if (nb.length > na.length && nb.contains(na)) {
                    drop[i] = true
                    break
                } else if (na == nb) {
                    if (a.confidence >= b.confidence) drop[j] = true else {
                        drop[i] = true
                        break
                    }
                }
            }
        }
        if (drop.any { it }) {
            val kept = lines.filterIndexed { idx, _ -> !drop[idx] }.toMutableList()
            lines.clear()
            lines.addAll(kept)
        }
    }

    /** 同一竖排列被切断成多段时（上下相邻、水平重叠、都偏竖排）合并为一列。 */
    internal fun mergeVerticalColumns(lines: List<OcrLine>): MutableList<OcrLine> {
        if (lines.size <= 1) return lines.toMutableList()
        val verticalIdx = lines.indices.filter { idx ->
            val l = lines[idx]
            l.vertical || l.height > l.width * 1.25f
        }
        if (verticalIdx.size <= 1) return lines.toMutableList()
        val n = verticalIdx.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }
        for (i in 0 until n) {
            val a = lines[verticalIdx[i]]
            for (j in i + 1 until n) {
                val b = lines[verticalIdx[j]]
                val xOverlap = min(a.right, b.right) - max(a.left, b.left)
                val minW = min(a.width, b.width).coerceAtLeast(1f)
                if (xOverlap < minW * 0.55f) continue
                // 同一列被切断的两段：中心对齐、宽度相近
                if (abs(a.cx - b.cx) > minW * 0.4f) continue
                val wRatio = max(a.width, b.width) / max(1f, minW)
                if (wRatio > 1.6f) continue
                val gap = max(a.top - b.bottom, b.top - a.bottom)
                val minH = min(a.height, b.height).coerceAtLeast(1f)
                if (gap > minH * 0.4f) continue
                if (gap < -minH * 0.3f) continue
                union(i, j)
            }
        }
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { ArrayList() }.add(i)
        }
        if (groups.values.all { it.size == 1 }) return lines.toMutableList()
        val removeIdx = HashSet<Int>()
        val toAdd = ArrayList<OcrLine>()
        for ((_, grp) in groups) {
            if (grp.size < 2) continue
            val groupLines = grp.map { lines[verticalIdx[it]] }.sortedBy { it.top }
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var r = -Float.MAX_VALUE
            var b = -Float.MAX_VALUE
            var confSum = 0f
            for (g in groupLines) {
                if (g.left < l) l = g.left
                if (g.top < t) t = g.top
                if (g.right > r) r = g.right
                if (g.bottom > b) b = g.bottom
                confSum += g.confidence
            }
            val text = joinCjkAware(groupLines.map { it.text })
            toAdd.add(OcrLine(text, confSum / groupLines.size, l, t, r, b, vertical = true))
            for (m in grp) removeIdx.add(verticalIdx[m])
        }
        val result = ArrayList<OcrLine>(lines.size)
        for (i in lines.indices) {
            if (!removeIdx.contains(i)) result.add(lines[i])
        }
        result.addAll(toAdd)
        return result
    }

    // ---------------- 假名注音过滤（局部邻接判定） ----------------

    /** 字形大小：竖排取列宽，横排取行高（整列长度不能代表假名大小，否则会把竖排假名台词误判为注音）。 */
    private fun glyphSize(l: OcrLine): Float =
        if (l.vertical || l.height > l.width * 1.25f) l.width else l.height

    internal fun filterRuby(lines: MutableList<OcrLine>) {
        if (lines.size < 2) return
        val drop = BooleanArray(lines.size)
        for (i in lines.indices) {
            val b = lines[i]
            if (!isKanaOnly(b.text)) continue
            val bSize = glyphSize(b)
            var bestBase: OcrLine? = null
            var bestDist = Float.MAX_VALUE
            for (j in lines.indices) {
                if (i == j) continue
                val c = lines[j]
                if (isKanaOnly(c.text)) continue
                if (!containsKanji(c.text)) continue
                val baseSize = glyphSize(c)
                if (baseSize < bSize * 1.18f) continue
                val dx = max(0f, max(b.left - c.right, c.left - b.right))
                val dy = max(0f, max(b.top - c.bottom, c.top - b.bottom))
                val reach = baseSize
                if (dx > reach * 1.1f || dy > reach * 1.1f) continue
                val d = hypot(dx, dy)
                if (d < bestDist) {
                    bestDist = d
                    bestBase = c
                }
            }
            val base = bestBase
            if (base != null && bSize < glyphSize(base) * 0.62f) drop[i] = true
        }
        if (drop.any { it }) {
            val kept = lines.filterIndexed { idx, _ -> !drop[idx] }.toMutableList()
            lines.clear()
            lines.addAll(kept)
        }
    }

    // ---------------- 游戏模式：段落合并 ----------------

    internal fun groupGame(lines: List<OcrLine>, medH: Float): List<RawUnit> {
        if (lines.isEmpty()) return emptyList()
        val vertical = lines.filter { isVerticalLine(it) }
        val horizontal = lines.filter { !isVerticalLine(it) }
        val out = ArrayList<RawUnit>()
        if (vertical.isNotEmpty()) {
            out.addAll(buildVerticalUnits(vertical, emptyList()))
        }
        if (horizontal.isNotEmpty()) {
            val sorted = horizontal.sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
            val paras = ArrayList<MutableList<OcrLine>>()
            for (line in sorted) {
                var best: MutableList<OcrLine>? = null
                var bestScore = 1.4f
                for (p in paras) {
                    val sc = gameLinkScore(p, line, medH)
                    if (sc > bestScore) {
                        bestScore = sc
                        best = p
                    }
                }
                if (best != null) best.add(line) else paras.add(mutableListOf(line))
            }
            for (group in paras) {
                val ordered = orderParagraphLines(group)
                val box = unionF(ordered)
                out.add(
                    RawUnit(
                        box = box,
                        eraseRects = listOf(box),
                        lines = ordered,
                        text = joinCjkAware(ordered.map { it.text }),
                        bubble = false,
                        vertical = false
                    )
                )
            }
        }
        if (vertical.isNotEmpty() && horizontal.isNotEmpty()) {
            out.sortWith(compareBy<RawUnit> { it.box.top }.thenBy { it.box.left })
        }
        return out
    }

    /**
     * 游戏对话行列合并评分：重叠度/对齐/字高相似度/行距惩罚，未结句加分；
     * 段落已有 ≥2 行时，与段落“众数行距（节奏）”接近额外加分。
     */
    private fun gameLinkScore(prev: MutableList<OcrLine>, line: OcrLine, medH: Float): Float {
        if (prev.isEmpty()) return -1f
        val last = prev.last()
        val box = unionF(prev)
        val overlap = min(line.right, box.right) - max(line.left, box.left)
        val minW = min(line.width, box.width).coerceAtLeast(1f)
        val overlapRatio = overlap / minW
        if (overlapRatio < 0.30f) return -1f
        val rowHMax = max(last.height, line.height)
        val rowHMin = min(last.height, line.height).coerceAtLeast(1f)
        if (rowHMax > rowHMin * 1.65f) return -1f
        val limitH = max(medH, rowHMax)
        val vGap = line.top - box.bottom
        val overlapY = min(line.bottom, last.bottom) - max(line.top, last.top)
        val sameRow = overlapY >= rowHMin * 0.45f
        if (!sameRow && (vGap > limitH * 1.0f || vGap < -limitH * 0.6f)) return -1f
        val maxW = max(last.width, line.width).coerceAtLeast(1f)
        val leftAlign = 1f - (abs(last.left - line.left) / maxW).coerceIn(0f, 1f)
        val rightAlign = 1f - (abs(last.right - line.right) / maxW).coerceIn(0f, 1f)
        val align = max(leftAlign, rightAlign)
        var score = overlapRatio * 1.5f + align * 1.0f + (rowHMin / rowHMax) * 0.6f -
            (max(0f, vGap) / limitH) * 1.0f
        val lastChar = last.text.trimEnd().lastOrNull()
        if (lastChar != null && lastChar !in "。！？.!?！？：:；;") score += 0.45f
        if (prev.size >= 2) {
            val ordered = prev.sortedBy { it.top }
            val gaps = ArrayList<Float>()
            for (i in 1 until ordered.size) {
                gaps.add((ordered[i].top - ordered[i - 1].bottom).coerceAtLeast(0f))
            }
            if (gaps.isNotEmpty()) {
                gaps.sort()
                val rhythm = gaps[gaps.size / 2]
                if (abs(vGap.coerceAtLeast(0f) - rhythm) <= max(8f, rhythm * 0.35f)) score += 0.35f
            }
        }
        return score
    }

    /** 段落内排序：先按垂直重叠聚类成视觉行，行内按 left、行间按 top，避免同一行被切成多段时语序错乱。 */
    internal fun orderParagraphLines(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size <= 1) return lines
        val sorted = lines.sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
        val rows = ArrayList<MutableList<OcrLine>>()
        val rowBoxes = ArrayList<BoxF>()
        for (l in sorted) {
            var placed = false
            for (i in rows.indices) {
                val rb = rowBoxes[i]
                val overlapY = min(l.bottom, rb.bottom) - max(l.top, rb.top)
                val minH = min(l.height, rb.height).coerceAtLeast(1f)
                if (overlapY >= minH * 0.45f) {
                    rows[i].add(l)
                    rowBoxes[i] = BoxF(min(rb.left, l.left), min(rb.top, l.top), max(rb.right, l.right), max(rb.bottom, l.bottom))
                    placed = true
                    break
                }
            }
            if (!placed) {
                rows.add(mutableListOf(l))
                rowBoxes.add(BoxF(l.left, l.top, l.right, l.bottom))
            }
        }
        val order = rows.indices.sortedBy { rowBoxes[it].top }
        val out = ArrayList<OcrLine>(lines.size)
        for (ri in order) {
            out.addAll(rows[ri].sortedBy { it.left })
        }
        return out
    }

    // ---------------- 漫画模式：气泡聚类 + 阅读顺序 ----------------

    internal fun groupManga(
        lines: List<OcrLine>,
        medH: Float,
        rubyBoxes: List<OcrLine> = emptyList()
    ): List<RawUnit> {
        if (lines.isEmpty()) return emptyList()
        val vertical = ArrayList<OcrLine>()
        val horizontal = ArrayList<OcrLine>()
        for (l in lines) {
            if (isVerticalLine(l)) vertical.add(l) else horizontal.add(l)
        }
        val vGroups = groupFreeVertical(vertical).map { it.toMutableList() }.toMutableList()
        val remainingH = ArrayList<OcrLine>()
        if (vGroups.isNotEmpty() && horizontal.isNotEmpty()) {
            for (hl in horizontal) {
                var best = -1
                var bestRatio = 0f
                for ((gi, g) in vGroups.withIndex()) {
                    val gb = unionF(g)
                    val ox = min(hl.right, gb.right) - max(hl.left, gb.left)
                    val oy = min(hl.bottom, gb.bottom) - max(hl.top, gb.top)
                    if (ox <= 0f || oy <= 0f) continue
                    // 仅把贴在竖排块顶部、与列框重叠的短横排行并入（如漫画气泡顶部的短横字），
                    // 中部覆盖的界面提示条仍保持独立
                    val nearTop = hl.top <= gb.top + (gb.bottom - gb.top) * 0.18f
                    if (!nearTop) continue
                    val inter = ox * oy
                    val minArea = min(hl.width * hl.height, gb.width * gb.height).coerceAtLeast(1f)
                    val ratio = inter / minArea
                    if (ratio >= 0.12f && ratio > bestRatio) {
                        bestRatio = ratio
                        best = gi
                    }
                }
                if (best >= 0) vGroups[best].add(hl) else remainingH.add(hl)
            }
        } else {
            remainingH.addAll(horizontal)
        }
        val units = ArrayList<RawUnit>()
        for (g in vGroups) {
            val ordered = g.sortedWith(compareByDescending<OcrLine> { it.cx }.thenBy { it.cy })
            val union = growWithRuby(unionF(ordered), rubyBoxes)
            units.add(
                RawUnit(
                    box = union,
                    eraseRects = listOf(union),
                    lines = ordered,
                    text = joinCjkAware(ordered.map { it.text }),
                    bubble = false,
                    vertical = true
                )
            )
        }
        if (remainingH.isNotEmpty()) {
            for (group in groupFreeHorizontal(remainingH)) {
                val ordered = orderParagraphLines(group)
                val union = growWithRuby(unionF(ordered), rubyBoxes)
                units.add(
                    RawUnit(
                        box = union,
                        eraseRects = listOf(union),
                        lines = ordered,
                        text = joinCjkAware(ordered.map { it.text }),
                        bubble = false,
                        vertical = false
                    )
                )
            }
        }
        return orderMangaUnits(units, medH)
    }

    /** 把相邻假名注音框并入所属文字块，确保覆盖卡片能够一并遮住注音。 */
    private fun growWithRuby(box: BoxF, rubyBoxes: List<OcrLine>): BoxF {
        if (rubyBoxes.isEmpty()) return box
        val margin = max(20f, min(max(box.width, box.height) * 0.10f, 72f))
        var l = box.left
        var t = box.top
        var r = box.right
        var b = box.bottom
        for (rb in rubyBoxes) {
            val near = rb.left <= r + margin && rb.right >= l - margin &&
                rb.top <= b + margin && rb.bottom >= t - margin
            if (!near) continue
            l = min(l, rb.left)
            t = min(t, rb.top)
            r = max(r, rb.right)
            b = max(b, rb.bottom)
        }
        return BoxF(l, t, r, b)
    }

    /** 竖排文字块：按列从右到左、同列从上到下排序，合并为竖排单元。 */
    private fun buildVerticalUnits(vertical: List<OcrLine>, rubyBoxes: List<OcrLine>): List<RawUnit> {
        return groupFreeVertical(vertical).map { g ->
            val ordered = g.sortedWith(compareByDescending<OcrLine> { it.cx }.thenBy { it.cy })
            val union = growWithRuby(unionF(ordered), rubyBoxes)
            RawUnit(
                box = union,
                eraseRects = listOf(union),
                lines = ordered,
                text = joinCjkAware(ordered.map { it.text }),
                bubble = false,
                vertical = true
            )
        }
    }

    /** 行与段落尾行的合并评分：重叠度、对齐方式、字高相似度、行距惩罚，未结句时加分。 */
    private fun paragraphLinkScore(prevLast: OcrLine, row: OcrLine): Float {
        val hMax = max(prevLast.height, row.height)
        val hMin = min(prevLast.height, row.height).coerceAtLeast(1f)
        if (hMax > hMin * 2.3f) return -1f
        val vGap = row.top - prevLast.bottom
        if (vGap > hMax * 1.15f || vGap < -hMax * 0.6f) return -1f
        val overlap = min(prevLast.right, row.right) - max(prevLast.left, row.left)
        val minW = min(prevLast.width, row.width).coerceAtLeast(1f)
        val overlapRatio = overlap / minW
        if (overlapRatio < 0.25f) return -1f
        val maxW = max(prevLast.width, row.width).coerceAtLeast(1f)
        val leftAlign = 1f - (abs(prevLast.left - row.left) / maxW).coerceIn(0f, 1f)
        val rightAlign = 1f - (abs(prevLast.right - row.right) / maxW).coerceIn(0f, 1f)
        val centerAlign = 1f - (abs(prevLast.cx - row.cx) / maxW).coerceIn(0f, 1f)
        val align = max(leftAlign, max(rightAlign, centerAlign))
        val gapPenalty = (max(0f, vGap) / hMax) * 1.2f
        val heightSim = hMin / hMax
        var score = overlapRatio * 1.8f + align * 1.2f + heightSim * 0.8f - gapPenalty
        val lastChar = prevLast.text.trimEnd().lastOrNull()
        if (lastChar != null && lastChar !in "。！？.!?！？：:；;") score += 0.45f
        return score
    }

    /** 漫画自由文字（无气泡）：横排先合并行内碎片，再按对齐与行距合并为段落。 */
    internal fun groupFreeHorizontal(lines: List<OcrLine>): List<List<OcrLine>> {
        if (lines.isEmpty()) return emptyList()
        val rows = ArrayList<MutableList<OcrLine>>()
        for (line in lines.sortedWith(compareBy<OcrLine> { it.cy }.thenBy { it.left })) {
            var placed = false
            for (row in rows) {
                val rb = unionF(row)
                val overlapY = min(line.bottom, rb.bottom) - max(line.top, rb.top)
                if (overlapY >= min(line.height, rb.height) * 0.5f) {
                    row.add(line)
                    placed = true
                    break
                }
            }
            if (!placed) rows.add(mutableListOf(line))
        }
        val mergedRows = ArrayList<OcrLine>()
        for (row in rows) {
            val sorted = row.sortedBy { it.left }
            var cur = sorted.first()
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                val gap = next.left - cur.right
                val hMax = max(cur.height, next.height)
                val hMin = min(cur.height, next.height).coerceAtLeast(1f)
                val aligned = abs(cur.cy - next.cy) <= hMax * 0.5f
                if (gap <= hMax * 0.9f && hMax <= hMin * 1.8f && aligned) {
                    cur = OcrLine(
                        text = joinCjkAware(listOf(cur.text, next.text)),
                        confidence = min(cur.confidence, next.confidence),
                        left = min(cur.left, next.left),
                        top = min(cur.top, next.top),
                        right = max(cur.right, next.right),
                        bottom = max(cur.bottom, next.bottom),
                        vertical = false
                    )
                } else {
                    mergedRows.add(cur)
                    cur = next
                }
            }
            mergedRows.add(cur)
        }
        val paras = ArrayList<MutableList<OcrLine>>()
        for (row in mergedRows.sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })) {
            var bestPara: MutableList<OcrLine>? = null
            var bestScore = 1.35f
            for (p in paras) {
                val hMinP = min(p.minOf { it.height }, row.height).coerceAtLeast(1f)
                val hMaxP = max(p.maxOf { it.height }, row.height)
                if (hMaxP > hMinP * 2.4f) continue
                val score = paragraphLinkScore(p.last(), row)
                if (score > bestScore) {
                    bestScore = score
                    bestPara = p
                }
            }
            if (bestPara != null) bestPara.add(row) else paras.add(mutableListOf(row))
        }
        return paras.map { orderParagraphLines(it) }
    }

    /** 漫画自由文字（无气泡）：并排竖排列合并为同一段（列间距小、字宽相近、上下对齐）。 */
    internal fun groupFreeVertical(lines: List<OcrLine>): List<List<OcrLine>> {
        if (lines.size <= 1) return if (lines.isEmpty()) emptyList() else listOf(lines)
        val n = lines.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }
        for (i in 0 until n) {
            val a = lines[i]
            for (j in i + 1 until n) {
                val b = lines[j]
                val wMax = max(a.width, b.width)
                val wMin = min(a.width, b.width).coerceAtLeast(1f)
                if (wMax > wMin * 1.7f) continue
                val xOverlap = min(a.right, b.right) - max(a.left, b.left)
                // 同一竖列被切成上下两段：中心对齐、上下间距小
                if (xOverlap >= wMin * 0.55f && abs(a.cx - b.cx) <= wMin * 0.4f) {
                    val vGap = max(a.top - b.bottom, b.top - a.bottom)
                    val minH = min(a.height, b.height).coerceAtLeast(1f)
                    if (vGap <= minH * 0.4f && vGap >= -minH * 0.3f) {
                        union(i, j)
                        continue
                    }
                }
                val xGap = max(0f, max(a.left - b.right, b.left - a.right))
                if (xGap > wMax * 1.2f) continue
                val vOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
                val minH = min(a.height, b.height).coerceAtLeast(1f)
                if (vOverlap < minH * 0.35f) continue
                val hMax = max(a.height, b.height)
                val edgeDiff = min(abs(a.top - b.top), abs(a.bottom - b.bottom))
                if (edgeDiff > hMax * 0.45f) continue
                union(i, j)
            }
        }
        val byRoot = LinkedHashMap<Int, MutableList<OcrLine>>()
        for (i in 0 until n) byRoot.getOrPut(find(i)) { ArrayList() }.add(lines[i])
        return byRoot.values.toList()
    }

    private fun buildMangaUnit(group: List<OcrLine>, bubbleRect: BoxF?): RawUnit {
        val verticalCount = group.count { it.height > it.width * 1.15f }
        val vertical = verticalCount * 2 >= group.size
        val ordered = if (vertical) {
            // 竖排：列从右到左，同一列从上到下
            group.sortedWith(compareByDescending<OcrLine> { it.cx }.thenBy { it.cy })
        } else {
            group.sortedWith(compareBy<OcrLine> { it.cy }.thenBy { it.cx })
        }
        val text = joinCjkAware(ordered.map { it.text })
        val union = unionF(ordered)
        val box = bubbleRect ?: union
        return RawUnit(
            box = box,
            eraseRects = listOf(box),
            lines = ordered,
            text = text,
            bubble = bubbleRect != null,
            vertical = vertical
        )
    }

    private fun orderMangaUnits(units: List<RawUnit>, medH: Float): List<RawUnit> {
        if (units.isEmpty()) return units
        val rows = ArrayList<MutableList<RawUnit>>()
        val rowBoxes = ArrayList<BoxF>()
        for (u in units.sortedBy { it.box.top }) {
            var placed = false
            for (i in rows.indices) {
                val rb = rowBoxes[i]
                val overlapY = min(u.box.bottom, rb.bottom) - max(u.box.top, rb.top)
                val minH = min(u.box.height, rb.height).coerceAtLeast(1f)
                if (overlapY >= minH * 0.5f) {
                    rows[i].add(u)
                    rowBoxes[i] = BoxF(
                        min(rb.left, u.box.left), min(rb.top, u.box.top),
                        max(rb.right, u.box.right), max(rb.bottom, u.box.bottom)
                    )
                    placed = true
                    break
                }
            }
            if (!placed) {
                rows.add(mutableListOf(u))
                rowBoxes.add(u.box)
            }
        }
        val rowOrder = rows.indices.sortedBy { rowBoxes[it].top }
        val out = ArrayList<RawUnit>(units.size)
        for (ri in rowOrder) {
            // 漫画阅读顺序：每行从右到左
            out.addAll(rows[ri].sortedByDescending { it.box.cx })
        }
        return out
    }

    // ---------------- 工具 ----------------

    internal fun toRgb(pixels: IntArray): ByteArray {
        val rgb = ByteArray(pixels.size * 3)
        var j = 0
        for (p in pixels) {
            rgb[j++] = ((p shr 16) and 0xFF).toByte()
            rgb[j++] = ((p shr 8) and 0xFF).toByte()
            rgb[j++] = (p and 0xFF).toByte()
        }
        return rgb
    }

    /** 从整页 ARGB 像素数组中切出 (left,top,width,height) 区域的紧凑 RGB 字节；纯逻辑，便于单测。 */
    internal fun toRgbRegion(pixels: IntArray, stride: Int, left: Int, top: Int, width: Int, height: Int): ByteArray {
        val rgb = ByteArray(width * height * 3)
        var di = 0
        for (y in 0 until height) {
            val row = (top + y) * stride + left
            for (x in 0 until width) {
                val p = pixels[row + x]
                rgb[di++] = ((p shr 16) and 0xFF).toByte()
                rgb[di++] = ((p shr 8) and 0xFF).toByte()
                rgb[di++] = (p and 0xFF).toByte()
            }
        }
        return rgb
    }

    internal fun unionF(lines: List<OcrLine>): BoxF {
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (line in lines) {
            if (line.left < l) l = line.left
            if (line.top < t) t = line.top
            if (line.right > r) r = line.right
            if (line.bottom > b) b = line.bottom
        }
        return BoxF(l - 2f, t - 2f, r + 2f, b + 2f)
    }

    private fun medianHeight(lines: List<OcrLine>): Float {
        if (lines.isEmpty()) return 20f
        val hs = lines.map { glyphSize(it) }.sorted()
        return hs[hs.size / 2].coerceAtLeast(8f)
    }

    private fun isVerticalLine(l: OcrLine): Boolean = l.vertical || l.height > l.width * 1.25f

    private fun medianGlyphSize(lines: List<OcrLine>): Float {
        if (lines.isEmpty()) return 20f
        val ss = lines.map { glyphSize(it) }.sorted()
        return ss[ss.size / 2].coerceAtLeast(8f)
    }

    private const val MIN_OCR_CONF = 0.52f

    private val HUD_ACRONYMS = setOf(
        "AI", "HP", "MP", "SP", "EXP", "LV", "AP", "AD", "DPS", "UI", "UX", "OK", "ID",
        "IP", "TV", "PC", "CPU", "GPU", "FPS", "USB", "GPS", "NFC", "VR", "AR", "BGM", "SE"
    )

    private const val EDGE_DECOR = "|｜▌▍▎▏▶▷▸▹►▻►▼▽▾▿▲△▴▵◀◁◂◃◄◅●○◆◇■□▪▫★☆※→←↑↓↔↕ \t\u00A0\u3000\u200B\uFEFF"

    /** 去除行首尾装饰符号（竖线、光标、箭头、项目符号等）与零宽字符。 */
    internal fun cleanOcrText(raw: String): String {
        var l = 0
        var r = raw.length
        while (l < r && raw[l] in EDGE_DECOR) l++
        while (r > l && raw[r - 1] in EDGE_DECOR) r--
        return raw.substring(l, r).trim()
    }

    private val URL_OR_CODE = Regex(
        """(https?:/+|ftp:/+|www\.|(?:\d{1,3}\.){2,3}\d{1,3}|:\d{2,5}/|[A-Za-z0-9-]+\.(?:com|cn|net|org|io|jp|html?|php|dev|app)\b)""",
        RegexOption.IGNORE_CASE
    )

    /** URL / 域名 / 端口路径 / 版本号等不需要翻译的字符串。 */
    internal fun looksLikeUrlOrCode(text: String): Boolean {
        val t = text.trim()
        if (URL_OR_CODE.containsMatchIn(t)) return true
        // 路径/端口类字符占比过高（如 ".1:8768/manga."），普通数值如 "HP 120/200" 不误伤
        if (t.contains('/') && (t.contains(':') || t.contains('.'))) {
            val noisy = t.count { it.isDigit() || it in "./:_-*" }
            if (noisy * 2 >= t.length) return true
        }
        return false
    }

    internal fun isObviousNoise(text: String): Boolean =
        !isMeaningful(text) || looksLikeUrlOrCode(text) || hasRepeatedNoise(text)

    /**
     * 行级可用性过滤（借鉴 overlay-translator / playtranslate 的噪声策略）：
     * 置信度门槛、URL/乱码剔除、单字形图标剔除（仅保留高置信度单个中日文字符）。
     */
    internal fun isUsableLine(l: OcrLine): Boolean {
        if (l.confidence < MIN_OCR_CONF) return false
        val t = l.text.trim()
        if (t.isEmpty() || isObviousNoise(t)) return false
        var letters = 0
        var wordChars = 0
        var cjkCount = 0
        for (ch in t) {
            val code = ch.code
            val cjk = code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF
            if (ch.isLetter()) letters++
            if (cjk) cjkCount++
            if (ch.isLetterOrDigit() || cjk) wordChars++
        }
        if (letters == 0) return false
        // 源字符占比过低（标点/装饰/乱码为主）判噪：有效字符至少占 40%
        var coreChars = 0
        for (ch in t) {
            val code = ch.code
            if (ch.isLetterOrDigit() || code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF) coreChars++
        }
        if (coreChars * 10 < t.length * 4) return false
        // 仅过滤常见 HUD 缩写（AI / HP / EXP 等）；YES / NO / GO / BOSS 等短词仍翻译
        if (t.length <= 3 && t.all { it.code < 128 } && t.none { it.isLowerCase() } &&
            t in HUD_ACRONYMS
        ) return false
        // 短符号串（如 K/s、单个图标字母）不是可翻译正文；中日韩短句（如「承知！」）保留
        if (t.length <= 4 && cjkCount == 0 &&
            t.any { !it.isLetterOrDigit() && !it.isWhitespace() && it !in ".,!?'’\"-" }
        ) {
            return false
        }
        if (wordChars <= 1) return false
        return true
    }

    /** 顶部系统状态栏里的小号短文本（时间、电量、网速、屏幕共享胶囊等）不属于正文。 */
    internal fun isStatusBarNoise(l: OcrLine, pageH: Int): Boolean {
        if (pageH <= 0) return false
        if (l.bottom > pageH * 0.045f) return false
        if (l.height > pageH * 0.045f) return false
        return l.text.trim().length <= 8
    }

    private fun isMeaningful(text: String): Boolean {
        for (ch in text) {
            if (ch.isLetter()) return true
            val code = ch.code
            if (code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF) return true
        }
        return false
    }

    private fun containsKanji(text: String): Boolean {
        for (ch in text) {
            if (ch.code in 0x4E00..0x9FFF) return true
        }
        return false
    }

    private fun isKanaOnly(text: String): Boolean {
        var kana = 0
        for (ch in text) {
            when {
                ch.code in 0x3040..0x30FF -> kana++
                ch.isWhitespace() -> {}
                ch in "ー・「」『』（）()［］[]!?！？。、,.…〜~-—" -> {}
                else -> return false
            }
        }
        return kana > 0
    }

    private fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || code in 0xAC00..0xD7AF ||
            code in 0x3000..0x303F || code in 0xFF00..0xFFEF
    }

    fun joinCjkAware(parts: List<String>): String {
        val sb = StringBuilder()
        for (p in parts) {
            val t = p.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty()) {
                val a = sb[sb.length - 1]
                val b = t[0]
                if (!isCjkChar(a) && !isCjkChar(b)) sb.append(' ')
            }
            sb.append(t)
        }
        return sb.toString()
    }
}
