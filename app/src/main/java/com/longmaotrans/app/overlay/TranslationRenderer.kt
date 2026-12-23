package com.longmaotrans.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.longmaotrans.app.capture.RectI
import com.longmaotrans.app.core.WorkMode
import com.longmaotrans.app.pipeline.DisplayBlock
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 渲染项：已拿到译文的块，或仍在翻译中的原文块（显示骨架占位）。 */
sealed class RenderItem {
    abstract val block: DisplayBlock
    class Translated(override val block: DisplayBlock) : RenderItem()
    class Pending(override val block: DisplayBlock) : RenderItem()
    val pending: Boolean get() = this is Pending
}

/** 后台线程预渲染好的原位译文层内容，可直接交给 TranslationOverlayView 显示。 */
class PreparedOverlay(
    val blocks: List<Panel>,
    val holeXY: IntArray,
    val holePts: FloatArray
) {
    class Panel(
        val bitmap: Bitmap,
        val drawX: Float,
        val drawY: Float,
        val bgRect: RectF,
        val rectInt: RectI,
        val probePts: IntArray,
        val probeColors: IntArray,
        /** 译文尚未到达时的骨架占位面板。 */
        val skeleton: Boolean = false,
        /** 骨架占位的“呼吸”暗态位图（仅 skeleton 面板非空）。 */
        val altBitmap: Bitmap? = null,
        /** 渐进渲染复用键。 */
        val key: String = ""
    )
}

/**
 * 原位译文块离屏渲染器（后台线程）。
 *
 * 0.8 穿透窗口补偿：所有绘制目标色都收敛在安全色域 [51,204]，输出 = (目标×255 - 51×F)/204，
 * 静态画面成屏 == 目标色（无原文残影）。参考 PlayTranslate 的展现思路：
 *  - 自适应贴合：每块采样原文周围底色，亮底用浅色面板 + 深字、暗底用深色面板 + 浅字，
 *    文字带 1px 对比描边；高噪声/无帧时回退深墨卡片；
 *  - 漫画气泡：按气泡主色做色键遮罩 + toneMap 保留纸面纹理，只擦除文字笔画，气泡描边/尾巴保持原样；
 *  - 排版：所有块先经 [OverlayLayout] 求可放置区域（避让其他原文块与已放置面板，互不重叠），
 *    对齐跟随原文；漫画竖排 + CJK 译文按竖排堆叠，游戏与其余情况横排；字号受“不可断串”限制；
 *  - 过程反馈：译文未返回的块先画采样底色 + 静态底色上的骨架条（View 层做明暗呼吸），译完原位替换。
 */
object TranslationRenderer {
    const val WINDOW_ALPHA = PrecompMath.WINDOW_ALPHA
    private const val SAFE_MIN = PrecompMath.SAFE_MIN
    private const val SAFE_MAX = PrecompMath.SAFE_MAX
    private const val KEY_VERSION = 2L
    private const val CARD_BG = 0xFF333848.toInt()
    private const val CARD_TEXT = 0xFFC4C8CC.toInt()
    private const val CARD_BORDER = 0xFF4C5266.toInt()

    fun prepare(
        context: Context,
        items: List<RenderItem>,
        mode: WorkMode,
        showOriginal: Boolean,
        fontSizeSp: Int,
        minTextSp: Int,
        frame: Bitmap?,
        enablePinholes: Boolean,
        reuse: Map<String, PreparedOverlay.Panel>? = null
    ): PreparedOverlay {
        val dm = context.resources.displayMetrics
        val viewW = frame?.width ?: dm.widthPixels
        val viewH = frame?.height ?: dm.heightPixels
        val r = Renderer(dm.density, dm.scaledDensity, frame, viewW, viewH, mode, showOriginal, fontSizeSp, minTextSp.toFloat())
        val validIdx = ArrayList<Int>(items.size)
        val geoms = ArrayList<Geom>(items.size)
        for ((i, item) in items.withIndex()) {
            val g = r.geomOf(item.block)
            if (g != null) {
                validIdx.add(i)
                geoms.add(g)
            }
        }
        val slots = OverlayLayout.resolve(
            blocks = geoms.map { it.layoutBlock },
            viewW = viewW.toFloat(),
            viewH = viewH.toFloat(),
            margin = 4f * dm.density,
            padX = 5f * dm.density,
            padY = 4f * dm.density,
            gap = 2f * dm.density,
            minWidth = { vi -> r.desiredWidth(items[validIdx[vi]], geoms[vi]) }
        )
        val out = ArrayList<PreparedOverlay.Panel>(validIdx.size)
        val local = HashMap<String, PreparedOverlay.Panel>()
        for (vi in validIdx.indices) {
            val item = items[validIdx[vi]]
            val g = geoms[vi]
            val s = slots[vi]
            val key = r.panelKey(item, g, s)
            val cached = reuse?.get(key) ?: local[key]
            if (cached != null) {
                out.add(cached)
                local[key] = cached
                continue
            }
            val panel = r.render(item, g, s, key) ?: continue
            out.add(panel)
            local[key] = panel
        }
        return if (enablePinholes) {
            val rects = out.map { it.bgRect }
            val holes = generateHoles(rects, viewW, viewH)
            PreparedOverlay(out, holes, FloatArray(holes.size) { holes[it].toFloat() })
        } else {
            PreparedOverlay(out, IntArray(0), FloatArray(0))
        }
    }

    private data class Geom(
        val src: RectF,
        val lines: List<RectF>,
        val glyphPx: Float,
        val layoutBlock: OverlayLayout.Block
    )

    private data class HorizontalFit(
        val layout: StaticLayout,
        /** 同字号/同断行的描边版布局（先画描边再画填充，避免依赖 Layout 内部 paint 是否共享引用）。 */
        val outlineLayout: StaticLayout,
        val sp: Float
    )

    private data class VerticalFit(
        val tokens: List<MangaTextLayout.Token>,
        val weights: IntArray,
        val cols: List<MangaTextLayout.Column>,
        val sp: Float,
        val rowH: Float,
        val colW: Float,
        val padX: Float,
        val padY: Float
    )

    private class Renderer(
        private val density: Float,
        private val scaledDensity: Float,
        private val frame: Bitmap?,
        private val viewW: Int,
        private val viewH: Int,
        private val mode: WorkMode,
        private val showOriginal: Boolean,
        private val fontSizeSp: Int,
        minTextSpRaw: Float
    ) {
        private val padX = 5f * density
        private val padY = 4f * density
        private val margin = 4f * density
        private val minSp = minTextSpRaw.coerceIn(6f, 18f)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        // ---------------- 几何与复用键 ----------------

        fun geomOf(block: DisplayBlock): Geom? {
            val src = RectF()
            if (block.eraseRects.isNotEmpty()) {
                src.set(block.eraseRects[0])
                for (i in 1 until block.eraseRects.size) src.union(block.eraseRects[i])
            } else {
                src.set(block.rect)
            }
            src.left = src.left.coerceIn(0f, viewW.toFloat())
            src.top = src.top.coerceIn(0f, viewH.toFloat())
            src.right = src.right.coerceIn(src.left, viewW.toFloat())
            src.bottom = src.bottom.coerceIn(src.top, viewH.toFloat())
            if (src.width() < 8f || src.height() < 8f) return null

            val lines = ArrayList<RectF>(block.lineRects.size)
            for (r in block.lineRects) {
                val l = r.left.coerceIn(0f, viewW.toFloat())
                val t = r.top.coerceIn(0f, viewH.toFloat())
                val rr = r.right.coerceIn(l, viewW.toFloat())
                val bb = r.bottom.coerceIn(t, viewH.toFloat())
                if (rr - l > 1f && bb - t > 1f) lines.add(RectF(l, t, rr, bb))
            }
            val sizes = ArrayList<Float>(lines.size)
            for (r in lines) {
                if (r.width() > 4f && r.height() > 4f) {
                    sizes.add(if (r.height() > r.width() * 1.25f) r.width() else r.height())
                }
            }
            sizes.sort()
            val glyph = (if (sizes.isNotEmpty()) sizes[sizes.size / 2] else min(src.width(), src.height()))
                .coerceAtLeast(8f)
            val lineFr = if (lines.isEmpty()) listOf(FRect(src.left, src.top, src.right, src.bottom))
            else lines.map { FRect(it.left, it.top, it.right, it.bottom) }
            val lb = OverlayLayout.Block(
                src = FRect(src.left, src.top, src.right, src.bottom),
                lineRects = lineFr,
                vertical = block.vertical,
                bubble = block.bubble
            )
            return Geom(src, lines, glyph, lb)
        }

        fun desiredWidth(item: RenderItem, geom: Geom): Float {
            val text = if (item.pending) item.block.original.trim() else item.block.text.trim()
            if (text.isEmpty()) return 0f
            if (willVerticalStack(item, geom)) return 0f
            val targetPx = targetTextPx(geom.glyphPx)
            val content = min(text.length.coerceAtLeast(2), 4) * targetPx * 0.9f
            val runW = widestRunPx(text, minSp * scaledDensity)
            return max(content, runW) + 2f * padX
        }

        fun panelKey(item: RenderItem, g: Geom, s: OverlayLayout.Slot): String {
            var h = 1125899906842597L
            fun mix(v: Long) {
                h = 31L * h + v
            }
            val b = item.block
            mix(KEY_VERSION)
            mix(if (item.pending) 1L else 2L)
            mix(mode.ordinal.toLong())
            mix(if (showOriginal) 1L else 0L)
            mix(fontSizeSp.toLong())
            mix(minSp.toLong())
            mix(System.identityHashCode(frame).toLong())
            mix(b.text.hashCode().toLong())
            mix(b.original.hashCode().toLong())
            mix(if (b.bubble) 1L else 0L)
            mix(if (b.vertical) 1L else 0L)
            mix(b.rect.left.toInt().toLong()); mix(b.rect.top.toInt().toLong())
            mix(b.rect.right.toInt().toLong()); mix(b.rect.bottom.toInt().toLong())
            for (r in b.eraseRects) {
                mix(r.left.toInt().toLong()); mix(r.top.toInt().toLong())
                mix(r.right.toInt().toLong()); mix(r.bottom.toInt().toLong())
            }
            for (r in b.lineRects) {
                mix(r.left.toInt().toLong()); mix(r.top.toInt().toLong())
                mix(r.right.toInt().toLong()); mix(r.bottom.toInt().toLong())
            }
            mix(s.bounds.left.toInt().toLong()); mix(s.bounds.top.toInt().toLong())
            mix(s.bounds.right.toInt().toLong()); mix(s.bounds.bottom.toInt().toLong())
            mix(s.prefW.toInt().toLong())
            return java.lang.Long.toHexString(h)
        }

        private fun willVerticalStack(item: RenderItem, geom: Geom): Boolean {
            if (mode != WorkMode.MANGA || !geom.layoutBlock.vertical) return false
            val text = item.block.text.trim()
            return text.length >= 2 && isCjkDominantText(text)
        }

        private fun targetTextPx(glyphPx: Float): Float =
            (glyphPx * 0.98f).coerceIn(9.5f * density, 24f * scaledDensity)

        private fun maxSpFor(geom: Geom): Float {
            val autoMaxSp = (targetTextPx(geom.glyphPx) / scaledDensity).coerceIn(minSp, 24f)
            return if (fontSizeSp > 0) {
                if (fontSizeSp > autoMaxSp) fontSizeSp.toFloat().coerceIn(minSp, 24f)
                else autoMaxSp.coerceAtMost(fontSizeSp * 1.35f).coerceAtLeast(minSp)
            } else autoMaxSp
        }

        private fun widestRunPx(text: String, sizePx: Float): Float {
            measurePaint.textSize = sizePx
            var w = 0f
            for (run in OverlayText.unbreakableRuns(text)) {
                w = max(w, measurePaint.measureText(run))
            }
            return w
        }

        /** 用“不可断串”宽度限制最大字号，避免竖向空间富余时把英文长词从中间折断。 */
        private fun capMaxSpByRuns(text: String, availW: Float, ceilingSp: Float): Float {
            val w100 = widestRunPx(text, 100f)
            if (w100 <= 0f) return ceilingSp
            val fitPx = availW * 100f / w100
            val fitSp = fitPx / scaledDensity
            return fitSp.coerceIn(minSp, ceilingSp)
        }

        private fun outlineWidth(textPx: Float): Float =
            max(1f, min(3f * density, textPx * 0.055f))

        // ---------------- 单块渲染 ----------------

        fun render(item: RenderItem, geom: Geom, slot: OverlayLayout.Slot, key: String): PreparedOverlay.Panel? {
            val block = item.block
            if (!item.pending && block.text.trim().isEmpty()) return null
            val bubblePath = mode == WorkMode.MANGA && block.bubble && frame != null &&
                geom.src.width() >= 20f && geom.src.height() >= 20f
            if (bubblePath) {
                val p = renderBubble(item, geom, slot, key)
                if (p != null) return p
            }
            return renderCard(item, geom, slot, key)
        }

        // ---------------- 漫画气泡：保留纸面纹理 ----------------

        private fun renderBubble(
            item: RenderItem, geom: Geom, slot: OverlayLayout.Slot, key: String
        ): PreparedOverlay.Panel? {
            val f = frame ?: return null
            val block = item.block
            val src = geom.src
            val theme = sampleBubbleTheme(f, src)
            val themeColor = if (theme.color != -1) theme.color else ColorAdapt.rgb(200, 200, 204)
            val th = toneMapColor(themeColor)
            var safe = computeBubbleSafeArea(f, src, themeColor) ?: RectF(src)
            safe.left = safe.left.coerceIn(src.left, src.right)
            safe.top = safe.top.coerceIn(src.top, src.bottom)
            safe.right = safe.right.coerceIn(safe.left, src.right)
            safe.bottom = safe.bottom.coerceIn(safe.top, src.bottom)
            if (safe.width() < 8f || safe.height() < 8f) safe = RectF(src)

            val li = floor(src.left).toInt().coerceIn(0, max(0, viewW - 8))
            val ti = floor(src.top).toInt().coerceIn(0, max(0, viewH - 8))
            val ri = ceil(src.right).toInt().coerceIn(li + 8, viewW)
            val bi = ceil(src.bottom).toInt().coerceIn(ti + 8, viewH)
            val w = ri - li
            val h = bi - ti
            if (w <= 0 || h <= 0) return null

            val target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            if (!buildBubbleBackground(target, block, li, ti, w, h, themeColor, th)) {
                target.recycle()
                return null
            }
            val palette = run {
                val basePal = ColorAdapt.palette(themeColor)
                val ink = if (!item.pending) sampleInk(f, block.lineRects, themeColor) else null
                basePal.copy(
                    bg = th,
                    text = ColorAdapt.inkTextOr(th, ink, basePal.lightBg) ?: basePal.text
                )
            }

            val inset = max(2f * density, min(safe.width(), safe.height()) * 0.04f)
            val content = RectF(
                safe.left - li + inset,
                safe.top - ti + inset,
                safe.right - li - inset,
                safe.bottom - ti - inset
            )
            if (content.width() < 6f || content.height() < 6f) {
                target.recycle()
                return null
            }
            val canvas = Canvas(target)
            val barColor = skeletonBarColor(palette)
            if (item.pending) {
                drawSkeleton(canvas, content, barColor, vertical = block.vertical, align = OverlayLayout.Align.CENTER)
            } else if (willVerticalStack(item, geom)) {
                if (!drawVerticalText(canvas, content, block.text.trim(), palette, geom)) {
                    drawHorizontalText(canvas, content, block, block.text.trim(), palette, OverlayLayout.Align.CENTER, geom, drawOriginal = false)
                }
            } else {
                drawHorizontalText(canvas, content, block, block.text.trim(), palette, OverlayLayout.Align.CENTER, geom, drawOriginal = false)
            }
            return finishPanel(target, li, ti, ri, bi, palette.bg, item.pending, barColor, key)
        }

        /**
         * 气泡背景重建（色键遮罩 + toneMap）：
         *  - 像素 toneMap 到安全色域 [51,204]，与遮罩外真实画面之间由气泡描边自然分隔；
         *  - 只保留接近气泡主色的纸面像素（保留纸纹/渐变），描边、尾巴、插画等非主色像素保持透明；
         *  - 原文行框内与主色差异大的像素判为笔画（膨胀一圈覆盖抗锯齿），用 toneMap 后的主色填补。
         * 返回 false 表示主色覆盖率过低（不像均匀气泡），由调用方回退自适应卡片。
         */
        private fun buildBubbleBackground(
            target: Bitmap, block: DisplayBlock, left: Int, top: Int, w: Int, h: Int,
            themeColor: Int, th: Int
        ): Boolean {
            val f = frame ?: return false
            val fw = f.width
            val fh = f.height
            val x0 = max(left, 0)
            val y0 = max(top, 0)
            val x1 = min(left + w, fw)
            val y1 = min(top + h, fh)
            if (x1 <= x0 || y1 <= y0) return false
            val sw = x1 - x0
            val sh = y1 - y0
            val fp = IntArray(sw * sh)
            f.getPixels(fp, 0, sw, x0, y0, sw, sh)
            val ox = x0 - left
            val oy = y0 - top

            val tr = ColorAdapt.red(th)
            val tg = ColorAdapt.green(th)
            val tb = ColorAdapt.blue(th)
            fun distTone(p: Int): Int {
                val tp = toneMapColor(p)
                return abs(ColorAdapt.red(tp) - tr) + abs(ColorAdapt.green(tp) - tg) + abs(ColorAdapt.blue(tp) - tb)
            }

            val ink = BooleanArray(w * h)
            val pad = max(2f, 1.8f * density)
            for (r in block.lineRects) {
                val cl = (floor(r.left - pad).toInt() - left).coerceIn(0, w)
                val ct = (floor(r.top - pad).toInt() - top).coerceIn(0, h)
                val cr = (ceil(r.right + pad).toInt() - left).coerceIn(0, w)
                val cb = (ceil(r.bottom + pad).toInt() - top).coerceIn(0, h)
                if (cr <= cl || cb <= ct) continue
                for (y in ct until cb) {
                    val sy = y - oy
                    if (sy < 0 || sy >= sh) continue
                    val row = y * w
                    val srow = sy * sw
                    for (x in cl until cr) {
                        val sx = x - ox
                        if (sx < 0 || sx >= sw) continue
                        if (distTone(fp[srow + sx]) > 96) ink[row + x] = true
                    }
                }
            }
            val dil = ink.copyOf()
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    if (ink[i]) continue
                    if (ink[i - 1] || ink[i + 1] || ink[i - w] || ink[i + w] ||
                        ink[i - w - 1] || ink[i - w + 1] || ink[i + w - 1] || ink[i + w + 1]
                    ) dil[i] = true
                }
            }
            // toneMap 每个像素并标记“接近气泡主色”的纸面像素
            val toneVal = IntArray(w * h)
            val themeLike = BooleanArray(w * h)
            for (yy in 0 until sh) {
                val srow = yy * sw
                val drow = (oy + yy) * w + ox
                for (xx in 0 until sw) {
                    val di = drow + xx
                    val p = toneMapColor(fp[srow + xx])
                    toneVal[di] = p
                    val d = abs(ColorAdapt.red(p) - tr) + abs(ColorAdapt.green(p) - tg) + abs(ColorAdapt.blue(p) - tb)
                    if (d <= 96) themeLike[di] = true
                }
            }
            // 只保留与气泡内部连通的纸面像素（从笔画周围与中心播种做连通域），
            // 避免把气泡外、被描边隔开的同色页面/背景也涂进面板。
            val keep = BooleanArray(w * h)
            val queue = IntArray(w * h)
            var qHead = 0
            var qTail = 0
            fun seed(idx: Int) {
                if (themeLike[idx] && !keep[idx]) {
                    keep[idx] = true
                    queue[qTail++] = idx
                }
            }
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    if (ink[i] || dil[i]) {
                        if (themeLike[i - 1]) seed(i - 1)
                        if (themeLike[i + 1]) seed(i + 1)
                        if (themeLike[i - w]) seed(i - w)
                        if (themeLike[i + w]) seed(i + w)
                    }
                }
            }
            seed((h / 2) * w + (w / 2))
            while (qHead < qTail) {
                val idx = queue[qHead++]
                val x = idx % w
                val y = idx / w
                if (x > 0) seed(idx - 1)
                if (x < w - 1) seed(idx + 1)
                if (y > 0) seed(idx - w)
                if (y < h - 1) seed(idx + w)
            }

            // 擦除区域用周围纸面像素做邻域扩散填补（保留渐变/色调，而不是整块平涂 th）；
            // 扩散不到（离纸面过远）的像素再回退 th。
            val fill = IntArray(w * h)
            for (i in fill.indices) if (keep[i]) fill[i] = toneVal[i]
            val updates = IntArray(w * h)
            val updateCols = IntArray(w * h)
            for (iter in 0 until 16) {
                var upd = 0
                for (y in 1 until h - 1) {
                    val row = y * w
                    for (x in 1 until w - 1) {
                        val i = row + x
                        if (!dil[i] || keep[i] || fill[i] != 0) continue
                        var r = 0
                        var g = 0
                        var b = 0
                        var cnt = 0
                        fun acc(j: Int) {
                            val c = fill[j]
                            if (c != 0) {
                                r += ColorAdapt.red(c)
                                g += ColorAdapt.green(c)
                                b += ColorAdapt.blue(c)
                                cnt++
                            }
                        }
                        acc(i - 1); acc(i + 1); acc(i - w); acc(i + w)
                        if (cnt > 0) {
                            updates[upd] = i
                            updateCols[upd] = ColorAdapt.rgb(r / cnt, g / cnt, b / cnt)
                            upd++
                        }
                    }
                }
                if (upd == 0) break
                for (k in 0 until upd) fill[updates[k]] = updateCols[k]
            }

            val tp = IntArray(w * h)
            var covered = 0
            for (i in tp.indices) {
                if (dil[i]) {
                    tp[i] = if (fill[i] != 0) fill[i] else th
                    covered++
                } else if (keep[i]) {
                    tp[i] = toneVal[i]
                    covered++
                }
            }
            if (covered * 100 < w * h * 18) return false
            target.setPixels(tp, 0, w, 0, 0, w, h)
            return true
        }

        // ---------------- 自适应卡片 / 深墨回退 ----------------

        private fun renderCard(
            item: RenderItem, geom: Geom, slot: OverlayLayout.Slot, key: String
        ): PreparedOverlay.Panel? {
            val block = item.block
            val src = geom.src
            val pending = item.pending
            val text = block.text.trim()
            val sample = if (frame != null) sampleBackground(frame, src) else BgSample(-1, 0, 99f)
            val adaptive = frame != null && sample.color != -1 && sample.lumaStd <= ColorAdapt.BUSY_STD
            val palette = if (adaptive) {
                val basePal = ColorAdapt.palette(sample.color)
                if (pending) basePal else {
                    val inkRects = if (block.lineRects.isNotEmpty()) block.lineRects else listOf(src)
                    ColorAdapt.palette(sample.color, sampleInk(frame!!, inkRects, sample.color))
                }
            } else ColorAdapt.FALLBACK_DARK
            val align = slot.align
            val w = slot.prefW.coerceAtMost(slot.bounds.width)
            val contentW = max(8f, w - 2f * padX)

            var origH = 0f
            var origPaint: TextPaint? = null
            if (!pending && showOriginal && block.original.isNotBlank()) {
                val op = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = ColorAdapt.mixSafe(palette.bg, palette.text, 0.58f)
                    textSize = 9.5f * scaledDensity
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                }
                val lh = (op.descent() - op.ascent()) * 1.1f
                if (slot.bounds.height >= lh * 2.4f) {
                    origH = lh + 2f * density
                    origPaint = op
                }
            }
            val allowedContentH = max(1f, slot.bounds.height - 2f * padY - origH)

            val vertStack = !pending && willVerticalStack(item, geom)
            var hFit: HorizontalFit? = null
            if (!pending && !vertStack) {
                val la = layoutAlign(align)
                val ceiling = capMaxSpByRuns(text, contentW, maxSpFor(geom))
                hFit = prepareHorizontalFit(text, contentW, allowedContentH, ceiling, minSp, la, palette.text, palette.outline)
            }
            val baseH = src.height() + 2f * padY
            val panelH = when {
                pending || vertStack -> min(baseH, slot.bounds.height).coerceAtLeast(min(src.height(), slot.bounds.height))
                else -> max(src.height(), origH + hFit!!.layout.height + 2f * padY).coerceAtMost(slot.bounds.height)
            }

            var left = slot.anchorCx - w * 0.5f
            left = left.coerceIn(slot.bounds.left, max(slot.bounds.left, slot.bounds.right - w))
            var top = slot.anchorCy - panelH * 0.5f
            top = top.coerceIn(slot.bounds.top, max(slot.bounds.top, slot.bounds.bottom - panelH))

            val li = floor(left).toInt().coerceIn(0, max(0, viewW - 8))
            val ti = floor(top).toInt().coerceIn(0, max(0, viewH - 8))
            val ri = ceil(left + w).toInt().coerceIn(li + 8, viewW)
            val bi = ceil(top + panelH).toInt().coerceIn(ti + 8, viewH)
            val pw = ri - li
            val ph = bi - ti
            if (pw <= 0 || ph <= 0) return null

            val target = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(target)
            val radius = min((geom.glyphPx * 0.35f).coerceIn(6f * density, 10f * density), min(pw, ph) * 0.24f)
            fillPaint.color = palette.bg
            canvas.drawRoundRect(0f, 0f, pw.toFloat(), ph.toFloat(), radius, radius, fillPaint)
            strokePaint.color = palette.border
            strokePaint.strokeWidth = max(1f, 0.8f * density)
            val half = strokePaint.strokeWidth * 0.5f
            canvas.drawRoundRect(half, half, pw - half, ph - half, radius, radius, strokePaint)

            val offX = left - li
            val offY = top - ti
            val barColor = skeletonBarColor(palette)
            val contentRect = RectF(padX + offX, padY + offY, pw - padX, ph - padY)
            if (contentRect.width() < 4f || contentRect.height() < 4f) {
                target.recycle()
                return null
            }
            if (pending) {
                drawSkeleton(canvas, contentRect, barColor, vertical = block.vertical && mode == WorkMode.MANGA, align = align)
            } else if (vertStack) {
                if (!drawVerticalText(canvas, contentRect, text, palette, geom)) {
                    drawHorizontalText(canvas, contentRect, block, text, palette, OverlayLayout.Align.CENTER, geom, drawOriginal = false)
                }
            } else {
                drawCardHorizontal(canvas, contentRect, block, text, palette, align, geom, hFit!!, origH, origPaint, panelH, offY)
            }
            return finishPanel(target, li, ti, ri, bi, palette.bg, pending, barColor, key)
        }

        private fun drawCardHorizontal(
            canvas: Canvas, content: RectF, block: DisplayBlock, text: String,
            palette: ColorAdapt.Palette, align: OverlayLayout.Align, geom: Geom,
            fit: HorizontalFit, origH: Float, origPaint: TextPaint?, panelH: Float, offY: Float
        ) {
            val availH = panelH - 2f * padY - origH
            if (origPaint != null && origH > 0f) {
                val origText = TextUtils.ellipsize(
                    block.original.trim(), origPaint, content.width(), TextUtils.TruncateAt.END
                ).toString()
                val ow = origPaint.measureText(origText)
                val ox = when (align) {
                    OverlayLayout.Align.LEFT -> content.left
                    OverlayLayout.Align.RIGHT -> content.right - ow
                    OverlayLayout.Align.CENTER -> content.left + (content.width() - ow) * 0.5f
                }
                canvas.save()
                canvas.clipRect(content.left, content.top, content.right, content.top + origH)
                canvas.drawText(origText, ox, content.top - origPaint.ascent(), origPaint)
                canvas.restore()
            }
            val textTop = content.top + origH
            val drawTop = textTop + max(0f, (availH - fit.layout.height) * 0.5f)
            canvas.save()
            canvas.clipRect(content.left, textTop, content.right, content.bottom)
            canvas.translate(content.left, drawTop)
            fit.outlineLayout.draw(canvas)
            fit.layout.draw(canvas)
            canvas.restore()
        }

        /** 气泡/竖排失败时在给定区域内横排绘制（居中）。 */
        private fun drawHorizontalText(
            canvas: Canvas, area: RectF, block: DisplayBlock, text: String,
            palette: ColorAdapt.Palette, align: OverlayLayout.Align, geom: Geom, drawOriginal: Boolean
        ) {
            if (area.width() < 6f || area.height() < 6f) return
            val ceiling = capMaxSpByRuns(text, area.width(), maxSpFor(geom))
            val fit = prepareHorizontalFit(text, area.width(), area.height(), ceiling, minSp, layoutAlign(align), palette.text, palette.outline)
            val drawTop = area.top + max(0f, (area.height() - fit.layout.height) * 0.5f)
            canvas.save()
            canvas.clipRect(area.left, area.top, area.right, area.bottom)
            canvas.translate(area.left, drawTop)
            fit.outlineLayout.draw(canvas)
            fit.layout.draw(canvas)
            canvas.restore()
        }

        private fun layoutAlign(a: OverlayLayout.Align): Layout.Alignment = when (a) {
            OverlayLayout.Align.LEFT -> Layout.Alignment.ALIGN_NORMAL
            OverlayLayout.Align.CENTER -> Layout.Alignment.ALIGN_CENTER
            OverlayLayout.Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        }

        // ---------------- 骨架占位 ----------------

        private fun skeletonBarColor(p: ColorAdapt.Palette): Int =
            ColorAdapt.mixSafe(p.bg, p.text, 0.30f)

        private fun drawSkeleton(
            canvas: Canvas, area: RectF, barColor: Int, vertical: Boolean, align: OverlayLayout.Align
        ) {
            val aw = area.width()
            val ah = area.height()
            if (aw < 6f || ah < 6f) return
            fillPaint.color = barColor
            if (vertical) {
                val n = 3
                val barW = min(max(2f * density, aw * 0.16f), aw / (2f * n - 1f))
                val step = (aw - barW) / n
                for (col in 0 until n) {
                    val frac = if (col == n - 1) 0.58f else 0.86f
                    val bh = ah * frac
                    val cx = area.right - barW * 0.5f - step * col
                    val t = area.top + (ah - bh) * 0.5f
                    val r = min(barW * 0.5f, 3f * density)
                    canvas.drawRoundRect(RectF(cx - barW * 0.5f, t, cx + barW * 0.5f, t + bh), r, r, fillPaint)
                }
            } else {
                val n = 3
                val barH = min(max(2f * density, ah * 0.13f), ah / (2f * n - 1f))
                val gap = (ah - barH * n) / (n + 1)
                val fracs = floatArrayOf(0.86f, 0.86f, 0.56f)
                for (i in 0 until n) {
                    val bw = (aw - 2f * density) * fracs[i]
                    val l = when (align) {
                        OverlayLayout.Align.LEFT -> area.left
                        OverlayLayout.Align.RIGHT -> area.right - bw
                        OverlayLayout.Align.CENTER -> area.left + (aw - bw) * 0.5f
                    }
                    val t = area.top + gap * (i + 1) + barH * i
                    val r = barH * 0.5f
                    canvas.drawRoundRect(RectF(l, t, l + bw, t + barH), r, r, fillPaint)
                }
            }
        }

        private fun buildAltBitmap(src: Bitmap, barColor: Int, bg: Int): Bitmap? {
            return try {
                val w = src.width
                val h = src.height
                val alt = src.copy(Bitmap.Config.ARGB_8888, true) ?: return null
                val px = IntArray(w * h)
                alt.getPixels(px, 0, w, 0, 0, w, h)
                val br = ColorAdapt.red(barColor)
                val bgc = ColorAdapt.green(barColor)
                val bb = ColorAdapt.blue(barColor)
                val gr = ColorAdapt.red(bg)
                val gg = ColorAdapt.green(bg)
                val gb = ColorAdapt.blue(bg)
                for (i in px.indices) {
                    val p = px[i]
                    if ((p ushr 24) != 255) continue
                    val d = abs(ColorAdapt.red(p) - br) + abs(ColorAdapt.green(p) - bgc) + abs(ColorAdapt.blue(p) - bb)
                    if (d <= 30) {
                        val nr = (br + (gr - br) * 0.62f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
                        val ng = (bgc + (gg - bgc) * 0.62f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
                        val nb = (bb + (gb - bb) * 0.62f).toInt().coerceIn(SAFE_MIN, SAFE_MAX)
                        px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                    }
                }
                alt.setPixels(px, 0, w, 0, 0, w, h)
                alt
            } catch (_: Throwable) {
                null
            }
        }

        // ---------------- 输出面板：探针 + 预补偿 ----------------

        private fun finishPanel(
            target: Bitmap, li: Int, ti: Int, ri: Int, bi: Int,
            panelColor: Int, skeleton: Boolean, barColor: Int, key: String
        ): PreparedOverlay.Panel {
            val w = target.width
            val h = target.height
            val probePts = ArrayList<Int>(14)
            val probeCols = ArrayList<Int>(14)
            loop@ for (gy in 1..6) {
                for (gx in 1..10) {
                    val px = (w * gx / 11).coerceIn(1, w - 1)
                    val py = (h * gy / 7).coerceIn(1, h - 1)
                    val p = target.getPixel(px, py)
                    if (((p ushr 24) and 0xFF) >= 250) {
                        probePts.add(li + px)
                        probePts.add(ti + py)
                        probeCols.add(p and 0x00FFFFFF)
                        if (probeCols.size >= 7) break@loop
                    }
                }
            }
            val alt = if (skeleton) buildAltBitmap(target, barColor, panelColor) else null
            flattenAndCompensate(target, frame, li, ti, w, h, panelColor)
            if (alt != null) flattenAndCompensate(alt, frame, li, ti, w, h, panelColor)
            return PreparedOverlay.Panel(
                bitmap = target,
                drawX = li.toFloat(),
                drawY = ti.toFloat(),
                bgRect = RectF(li.toFloat(), ti.toFloat(), ri.toFloat(), bi.toFloat()),
                rectInt = RectI(li, ti, ri, bi),
                probePts = probePts.toIntArray(),
                probeColors = probeCols.toIntArray(),
                skeleton = skeleton,
                altBitmap = alt,
                key = key
            )
        }

        // ---------------- 横排 / 竖排排版 ----------------

        private fun buildTextPaint(sizePx: Float, color: Int): TextPaint =
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = sizePx
                this.color = color
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isSubpixelText = true
            }

        private fun buildStaticLayout(text: String, width: Int, paint: TextPaint, align: Layout.Alignment): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(align)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.08f)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

        /** 横排字号二分（0.25sp 精度）求最大可容纳字号；随后尝试 0.8/0.65 倍以减少行数。 */
        private fun prepareHorizontalFit(
            text: String, areaW: Float, areaH: Float, maxSp: Float, minSp: Float,
            align: Layout.Alignment, color: Int, outlineColor: Int
        ): HorizontalFit {
            val layoutW = max(8, areaW.toInt())
            val paint = buildTextPaint(minSp * scaledDensity, color)
            fun layoutAt(sp: Float): StaticLayout {
                paint.textSize = sp * scaledDensity
                return buildStaticLayout(text, layoutW, paint, align)
            }
            var bestSp = minSp
            var bestLayout = layoutAt(minSp)
            if (bestLayout.height <= areaH + 0.5f) {
                var lo = minSp
                var hi = max(minSp, maxSp)
                var guard = 0
                while (hi - lo > 0.25f && guard < 12) {
                    val mid = (lo + hi) * 0.5f
                    if (layoutAt(mid).height <= areaH + 0.5f) {
                        lo = mid
                        bestSp = mid
                    } else hi = mid
                    guard++
                }
                bestLayout = layoutAt(bestSp)
                for (factor in floatArrayOf(0.8f, 0.65f)) {
                    val candSp = bestSp * factor
                    if (candSp < minSp) continue
                    val cand = layoutAt(candSp)
                    if (cand.height <= areaH + 0.5f && cand.lineCount < bestLayout.lineCount) {
                        bestLayout = cand
                        bestSp = candSp
                        break
                    }
                }
            }
            // 以最终字号重建填充 layout 与同断行的描边 layout（描边版先画，再画填充）；
            // 多行时按禁则 + 均衡折行显式断行，避免末行只剩一字/标点落单。
            bestLayout = layoutAt(bestSp)
            val baseLayout = bestLayout
            var finalText = text
            val wrapped = OverlayText.wrapBalanced(text, layoutW.toFloat()) { s -> paint.measureText(s) }
            if (wrapped != text) {
                val balancedLayout = buildStaticLayout(wrapped, layoutW, paint, align)
                if (balancedLayout.height <= areaH + 0.5f && balancedLayout.lineCount <= baseLayout.lineCount) {
                    bestLayout = balancedLayout
                    finalText = wrapped
                }
            }
            val outlinePaint = TextPaint(paint).apply {
                this.color = outlineColor
                style = Paint.Style.STROKE
                strokeWidth = outlineWidth(bestSp * scaledDensity)
                strokeJoin = Paint.Join.ROUND
            }
            val outlineLayout = buildStaticLayout(finalText, layoutW, outlinePaint, align)
            return HorizontalFit(bestLayout, outlineLayout, bestSp)
        }

        private fun isCjkDominantText(text: String): Boolean {
            var letters = 0
            var cjk = 0
            for (ch in text) {
                val c = ch.code
                val isCjk = c in 0x3040..0x30FF || c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF || c in 0xF900..0xFAFF
                if (isCjk) cjk++
                if (ch.isLetter()) letters++
            }
            return cjk > 0 && cjk * 10 >= letters * 4
        }

        private fun drawVerticalText(
            canvas: Canvas, area: RectF, text: String, palette: ColorAdapt.Palette, geom: Geom
        ): Boolean {
            val tokens = MangaTextLayout.tokenize(text)
            if (tokens.isEmpty()) return false
            val fit = prepareVerticalFit(tokens, area.width(), area.height(), maxSpFor(geom), minSp) ?: return false
            drawVerticalContent(canvas, fit, area, palette.text, palette.outline, outlineWidth(fit.sp * scaledDensity))
            return true
        }

        /** 长英文/数字旋转串超过单列容量时按字符拆分成多段，保证能换列而不溢出。 */
        private fun expandRotatedTokens(
            tokens: List<MangaTextLayout.Token>, paint: TextPaint, sz: Float, rowH: Float, maxRows: Int
        ): List<MangaTextLayout.Token> {
            val maxWidth = maxRows * rowH - sz * 0.12f
            val out = ArrayList<MangaTextLayout.Token>(tokens.size + 2)
            for (tk in tokens) {
                if (!tk.rotated || tk.text.length <= 1 || paint.measureText(tk.text) <= maxWidth) {
                    out.add(tk)
                    continue
                }
                var rest = tk.text
                while (rest.isNotEmpty()) {
                    if (paint.measureText(rest) <= maxWidth) {
                        out.add(MangaTextLayout.Token(rest, rotated = true, closing = tk.closing, opening = tk.opening))
                        break
                    }
                    var lo = 1
                    var hi = rest.length
                    while (lo < hi) {
                        val mid = (lo + hi + 1) / 2
                        if (paint.measureText(rest.substring(0, mid)) <= maxWidth) lo = mid else hi = mid - 1
                    }
                    val take = lo.coerceAtLeast(1)
                    out.add(MangaTextLayout.Token(rest.substring(0, take), rotated = true))
                    rest = rest.substring(take)
                }
            }
            return out
        }

        private fun tokenWeight(tk: MangaTextLayout.Token, paint: TextPaint, sz: Float, rowH: Float): Int =
            if (tk.rotated && tk.text.length > 1) {
                max(1, ceil((paint.measureText(tk.text) + sz * 0.12f) / rowH).toInt())
            } else 1

        private fun tryVerticalFit(
            tokens: List<MangaTextLayout.Token>, areaW: Float, areaH: Float, sp: Float,
            paint: TextPaint
        ): VerticalFit? {
            val sz = sp * scaledDensity
            paint.textSize = sz
            val vPadX = min(2.5f * density, areaW * 0.03f)
            val vPadY = min(2.5f * density, areaH * 0.03f)
            val aw = areaW - vPadX * 2
            val ah = areaH - vPadY * 2
            if (aw < 8f || ah < 8f) return null
            val rowH = sz * 1.06f
            val colW = sz * 1.10f
            val maxRows = floor(ah / rowH).toInt().coerceAtLeast(1)
            val maxCols = floor(aw / colW).toInt().coerceAtLeast(1)
            if (maxCols < 1) return null
            val pieces = expandRotatedTokens(tokens, paint, sz, rowH, maxRows)
            val weights = IntArray(pieces.size) { tokenWeight(pieces[it], paint, sz, rowH) }
            if (weights.any { it > maxRows }) return null
            val cols = MangaTextLayout.splitBalanced(pieces, weights, maxRows, maxCols) ?: return null
            if (cols.isEmpty()) return null
            return VerticalFit(pieces, weights, cols, sp, rowH, colW, vPadX, vPadY)
        }

        /** 竖排二分求最大可读字号，并尝试 0.8/0.65 倍以减少列数。 */
        private fun prepareVerticalFit(
            tokens: List<MangaTextLayout.Token>, areaW: Float, areaH: Float, maxSp: Float, minSp: Float
        ): VerticalFit? {
            if (tokens.isEmpty()) return null
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
            val minFit = tryVerticalFit(tokens, areaW, areaH, minSp, paint) ?: return null
            var lo = minSp
            var hi = max(minSp, maxSp)
            var best = minFit
            var guard = 0
            while (hi - lo > 0.25f && guard < 12) {
                val mid = (lo + hi) * 0.5f
                val f = tryVerticalFit(tokens, areaW, areaH, mid, paint)
                if (f != null) {
                    lo = mid
                    best = f
                } else hi = mid
                guard++
            }
            for (factor in floatArrayOf(0.8f, 0.65f)) {
                val candSp = best.sp * factor
                if (candSp < minSp) continue
                val cand = tryVerticalFit(tokens, areaW, areaH, candSp, paint) ?: continue
                if (cand.cols.size < best.cols.size) {
                    best = cand
                    break
                }
            }
            return best
        }

        /** 漫画竖排绘制：英文数字串/长音/省略号/括号旋转 90°；先描边后填充；列从右到左、列内垂直居中。 */
        private fun drawVerticalContent(
            canvas: Canvas, fit: VerticalFit, area: RectF,
            textColor: Int, outlineColor: Int, ow: Float
        ) {
            val sizePx = fit.sp * scaledDensity
            val base = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = sizePx
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isSubpixelText = true
            }
            fun pass(outline: Boolean) {
                val paint = TextPaint(base)
                if (outline) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = ow
                    paint.strokeJoin = Paint.Join.ROUND
                    paint.color = outlineColor
                } else {
                    paint.style = Paint.Style.FILL
                    paint.color = textColor
                }
                val fm = paint.fontMetrics
                val glyphH = fm.descent - fm.ascent
                val aw = area.width() - fit.padX * 2
                val ah = area.height() - fit.padY * 2
                val startX = area.left + fit.padX + (aw - fit.cols.size * fit.colW) * 0.5f
                for ((ci, col) in fit.cols.withIndex()) {
                    val colLeft = startX + (fit.cols.size - 1 - ci) * fit.colW
                    val cx = colLeft + fit.colW * 0.5f
                    val colH = col.weight * fit.rowH
                    var y = area.top + fit.padY + ((ah - colH) * 0.5f).coerceAtLeast(0f)
                    for (i in col.start until col.endExclusive) {
                        val tk = fit.tokens[i]
                        val wgt = fit.weights[i].coerceAtLeast(1)
                        val tokH = wgt * fit.rowH
                        if (tk.rotated) {
                            val tw = paint.measureText(tk.text)
                            canvas.save()
                            canvas.translate(cx + (fm.ascent + fm.descent) * 0.5f, y + (tokH - tw) * 0.5f)
                            canvas.rotate(90f)
                            canvas.drawText(tk.text, 0f, 0f, paint)
                            canvas.restore()
                        } else {
                            val ch = tk.text
                            val tw = paint.measureText(ch)
                            var x = cx - tw * 0.5f
                            var baseline = y + (tokH - glyphH) * 0.5f - fm.ascent
                            if (tk.closing) {
                                x += sizePx * 0.08f
                                baseline -= sizePx * 0.08f
                            } else if (tk.opening) {
                                x -= sizePx * 0.08f
                                baseline += sizePx * 0.05f
                            }
                            canvas.drawText(ch, x, baseline, paint)
                        }
                        y += tokH
                    }
                }
            }
            pass(outline = true)
            pass(outline = false)
        }

        // ---------------- 气泡安全区 / 颜色采样 ----------------

        /**
         * 在气泡 bbox 内按“行内背景色区间”估算最大内接矩形，避开圆角、尾巴与不规则边缘。
         * 网格最多约 72×72，O(rows²) 求最大矩形。
         */
        private fun computeBubbleSafeArea(f: Bitmap, r: RectF, themeColor: Int): RectF? {
            val fw = f.width
            val fh = f.height
            val bw = r.width()
            val bh = r.height()
            if (bw < 20f || bh < 20f) return null
            val cols = min(72, max(8, (bw / 8f).toInt()))
            val rows = min(72, max(8, (bh / 8f).toInt()))
            val cellW = bw / cols
            val cellH = bh / rows
            val tr = ColorAdapt.red(themeColor)
            val tg = ColorAdapt.green(themeColor)
            val tb = ColorAdapt.blue(themeColor)
            val rowL = IntArray(rows) { -1 }
            val rowR = IntArray(rows) { -1 }
            for (gy in 0 until rows) {
                var first = -1
                var last = -1
                for (gx in 0 until cols) {
                    var hit = 0
                    var total = 0
                    for (sy in 0..1) {
                        for (sx in 0..1) {
                            val x = (r.left + (gx + 0.25f + 0.5f * sx) * cellW).toInt()
                            val y = (r.top + (gy + 0.25f + 0.5f * sy) * cellH).toInt()
                            if (x < 0 || y < 0 || x >= fw || y >= fh) continue
                            val c = f.getPixel(x, y)
                            val d = abs(((c shr 16) and 0xFF) - tr) + abs(((c shr 8) and 0xFF) - tg) + abs((c and 0xFF) - tb)
                            total++
                            if (d <= 120) hit++
                        }
                    }
                    if (total > 0 && hit * 2 >= total) {
                        if (first < 0) first = gx
                        last = gx
                    }
                }
                rowL[gy] = first
                rowR[gy] = last
            }
            var bestL = 0
            var bestR = -1
            var bestT = 0
            var bestB = -1
            var bestCells = 0
            for (top in 0 until rows) {
                if (rowL[top] < 0) continue
                var l = 0
                var rr = cols - 1
                for (bot in top until rows) {
                    if (rowL[bot] < 0) break
                    l = max(l, rowL[bot])
                    rr = min(rr, rowR[bot])
                    if (rr <= l) break
                    val cells = (rr - l + 1) * (bot - top + 1)
                    if (cells > bestCells) {
                        bestCells = cells
                        bestL = l
                        bestR = rr
                        bestT = top
                        bestB = bot
                    }
                }
            }
            if (bestR <= bestL || bestB < bestT) return null
            val res = RectF(
                r.left + bestL * cellW,
                r.top + bestT * cellH,
                r.left + (bestR + 1) * cellW,
                r.top + (bestB + 1) * cellH
            )
            if (res.width() < bw * 0.35f || res.height() < bh * 0.25f) return null
            return res
        }

        private data class BgSample(val color: Int, val luma: Int, val lumaStd: Float)

        private fun sampleBackground(f: Bitmap, r: RectF): BgSample {
            val fw = f.width
            val fh = f.height
            val l = r.left.toInt()
            val t = r.top.toInt()
            val rr = r.right.toInt()
            val b = r.bottom.toInt()
            val off = max(3, (3.5f * density).toInt())
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var sumL = 0.0
            var sumL2 = 0.0
            var n = 0
            fun add(x: Int, y: Int) {
                if (x < 0 || y < 0 || x >= fw || y >= fh) return
                val c = f.getPixel(x, y)
                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF
                sumR += cr; sumG += cg; sumB += cb
                val lm = (cr * 77 + cg * 150 + cb * 29) / 256.0
                sumL += lm
                sumL2 += lm * lm
                n++
            }
            val w = max(1, rr - l)
            val h = max(1, b - t)
            for (i in 0..11) {
                val x = l + w * i / 12
                add(x, t - off)
                add(x, b + off)
            }
            for (i in 0..7) {
                val y = t + h * i / 8
                add(l - off, y)
                add(rr + off, y)
            }
            if (n == 0) return BgSample(-1, 30, 40f)
            val rAvg = (sumR / n).toInt()
            val gAvg = (sumG / n).toInt()
            val bAvg = (sumB / n).toInt()
            val mean = sumL / n
            val variance = max(0.0, sumL2 / n - mean * mean)
            val color = (0xFF shl 24) or (rAvg shl 16) or (gAvg shl 8) or bAvg
            return BgSample(color, mean.toInt(), sqrt(variance).toFloat())
        }

        /**
         * 在原文行框内取与周围底色差异最大的像素（笔画核心 + 抗锯齿边），取前 20% 平均作为原墨色。
         * 采样不足或与底色差距过小时返回 null，由 [ColorAdapt.inkTextOr] 回退默认字色。
         */
        private fun sampleInk(f: Bitmap, rects: List<RectF>, bgColor: Int): Int? {
            if (rects.isEmpty()) return null
            val fw = f.width
            val fh = f.height
            val br = ColorAdapt.red(bgColor)
            val bg = ColorAdapt.green(bgColor)
            val bb = ColorAdapt.blue(bgColor)
            val cap = 1400
            val cols = IntArray(cap)
            val dists = IntArray(cap)
            var n = 0
            var maxD = 0
            for ((ri, r) in rects.withIndex()) {
                if (ri >= 16) break
                if (r.width() < 2f || r.height() < 2f) continue
                val gxN = 8
                val gyN = 5
                for (gy in 0 until gyN) {
                    val y = (r.top + r.height() * (gy + 0.5f) / gyN).toInt()
                    if (y < 0 || y >= fh) continue
                    for (gx in 0 until gxN) {
                        val x = (r.left + r.width() * (gx + 0.5f) / gxN).toInt()
                        if (x < 0 || x >= fw || n >= cap) continue
                        val c = f.getPixel(x, y)
                        val d = abs(ColorAdapt.red(c) - br) + abs(ColorAdapt.green(c) - bg) + abs(ColorAdapt.blue(c) - bb)
                        cols[n] = c
                        dists[n] = d
                        if (d > maxD) maxD = d
                        n++
                    }
                }
            }
            if (n < 6 || maxD < 100) return null
            val order = (0 until n).sortedByDescending { dists[it] }
            val take = (n / 5).coerceIn(8, 120).coerceAtMost(n)
            var sr = 0L
            var sg = 0L
            var sb = 0L
            var sumD = 0L
            for (k in 0 until take) {
                val c = cols[order[k]]
                sr += ColorAdapt.red(c)
                sg += ColorAdapt.green(c)
                sb += ColorAdapt.blue(c)
                sumD += dists[order[k]]
            }
            if (sumD / take < 85) return null
            return ColorAdapt.rgb((sr / take).toInt(), (sg / take).toInt(), (sb / take).toInt())
        }

        private fun sampleBubbleTheme(f: Bitmap, r: RectF): BgSample {
            val fw = f.width
            val fh = f.height
            val pts = 9
            val lumas = ArrayList<Double>(pts * pts)
            val rs = ArrayList<Int>(pts * pts)
            val gs = ArrayList<Int>(pts * pts)
            val bs = ArrayList<Int>(pts * pts)
            for (iy in 0 until pts) {
                for (ix in 0 until pts) {
                    val x = (r.left + r.width() * (0.08f + 0.84f * ix / (pts - 1))).toInt()
                    val y = (r.top + r.height() * (0.08f + 0.84f * iy / (pts - 1))).toInt()
                    if (x < 0 || y < 0 || x >= fw || y >= fh) continue
                    val c = f.getPixel(x, y)
                    val cr = (c shr 16) and 0xFF
                    val cg = (c shr 8) and 0xFF
                    val cb = c and 0xFF
                    lumas.add((cr * 77 + cg * 150 + cb * 29) / 256.0)
                    rs.add(cr); gs.add(cg); bs.add(cb)
                }
            }
            if (lumas.isEmpty()) return BgSample(-1, 240, 10f)
            val sorted = lumas.sorted()
            val median = sorted[sorted.size / 2]
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var sumL = 0.0
            var sumL2 = 0.0
            var n = 0
            for (i in lumas.indices) {
                val d = lumas[i] - median
                if (abs(d) <= 42.0) {
                    sumR += rs[i]; sumG += gs[i]; sumB += bs[i]
                    sumL += lumas[i]
                    sumL2 += lumas[i] * lumas[i]
                    n++
                }
            }
            if (n < 4) return BgSample(
                (0xFF shl 24) or (rs[0] shl 16) or (gs[0] shl 8) or bs[0],
                median.toInt(), 20f
            )
            val mean = sumL / n
            val variance = max(0.0, sumL2 / n - mean * mean)
            val color = (0xFF shl 24) or
                ((sumR / n).toInt() shl 16) or
                ((sumG / n).toInt() shl 8) or
                (sumB / n).toInt()
            return BgSample(color, mean.toInt(), sqrt(variance).toFloat())
        }

        // ---------------- 安全色域 / 预补偿 ----------------

        private fun toneChannel(c: Int): Int =
            SAFE_MIN + ((c.coerceIn(0, 255) * (SAFE_MAX - SAFE_MIN) + 127) / 255)

        private fun toneMapColor(color: Int): Int = ColorAdapt.rgb(
            toneChannel((color shr 16) and 0xFF),
            toneChannel((color shr 8) and 0xFF),
            toneChannel(color and 0xFF)
        )

        private fun flattenAndCompensate(
            bmp: Bitmap, frame: Bitmap?, left: Int, top: Int, w: Int, h: Int, panelColor: Int
        ) {
            val fw = frame?.width ?: 0
            val fh = frame?.height ?: 0
            val tp = IntArray(w * h)
            bmp.getPixels(tp, 0, w, 0, 0, w, h)
            val pr = (panelColor shr 16) and 0xFF
            val pg = (panelColor shr 8) and 0xFF
            val pb = panelColor and 0xFF
            for (i in tp.indices) {
                val p = tp[i]
                val a = (p ushr 24) and 0xFF
                if (a == 0 || a < 128) {
                    // 圆角/描边抗锯齿外缘：保持透明，让原画面透出形成圆角与细边，同时避免
                    // 半透明像素在 0.8 穿透窗口下无法精确反解（会留下方形硬边或残影）。
                    tp[i] = 0
                } else if (a < 255) {
                    // 内缘半透明：按 panelColor 预混为不透明目标色后再做亮度补偿
                    val r = ((p shr 16) and 0xFF)
                    val g = ((p shr 8) and 0xFF)
                    val b = (p and 0xFF)
                    val nr = (r + (pr - r) * (255 - a) / 255).coerceIn(0, 255)
                    val ng = (g + (pg - g) * (255 - a) / 255).coerceIn(0, 255)
                    val nb = (b + (pb - b) * (255 - a) / 255).coerceIn(0, 255)
                    tp[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
            if (frame != null && fw > 0 && fh > 0) {
                val x0 = max(left, 0)
                val y0 = max(top, 0)
                val x1 = min(left + w, fw)
                val y1 = min(top + h, fh)
                if (x1 > x0 && y1 > y0) {
                    val sw = x1 - x0
                    val sh = y1 - y0
                    val fp = IntArray(sw * sh)
                    frame.getPixels(fp, 0, sw, x0, y0, sw, sh)
                    val ox = x0 - left
                    val oy = y0 - top
                    for (yy in 0 until sh) {
                        val di = (oy + yy) * w + ox
                        val si = yy * sw
                        for (xx in 0 until sw) {
                            val idx = di + xx
                            val t = tp[idx]
                            if ((t ushr 24) == 0) continue
                            tp[idx] = compPixel(t, fp[si + xx])
                        }
                    }
                }
            } else {
                val f = 0xFF808080.toInt()
                for (i in tp.indices) {
                    if ((tp[i] ushr 24) != 0) tp[i] = compPixel(tp[i], f)
                }
            }
            bmp.setPixels(tp, 0, w, 0, 0, w, h)
        }

        private fun compPixel(t: Int, f: Int): Int {
            val tr = (t shr 16) and 0xFF
            val tg = (t shr 8) and 0xFF
            val tb = t and 0xFF
            val fr = (f shr 16) and 0xFF
            val fg = (f shr 8) and 0xFF
            val fb = f and 0xFF
            val cr = PrecompMath.encode(tr, fr)
            val cg = PrecompMath.encode(tg, fg)
            val cb = PrecompMath.encode(tb, fb)
            return (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
        }
    }

    private fun generateHoles(rects: List<RectF>, viewW: Int, viewH: Int): IntArray {
        var spacing = 16f
        val maxHoles = 1200.0
        val totalArea = rects.sumOf { (it.width().coerceAtLeast(0f) * it.height().coerceAtLeast(0f)).toDouble() }
        if (totalArea <= 0.0) return IntArray(0)
        val est = totalArea / (spacing * spacing)
        if (est > maxHoles) spacing = sqrt(totalArea / maxHoles).toFloat().coerceAtLeast(spacing)
        val pts = ArrayList<Int>(1000)
        for (r in rects) {
            val l = max(2f, r.left)
            val t = max(2f, r.top)
            val rr = min(viewW - 2f, r.right)
            val bb = min(viewH - 2f, r.bottom)
            if (rr <= l || bb <= t) continue
            var y = t + spacing * 0.5f
            while (y < bb) {
                var x = l + spacing * 0.5f
                while (x < rr) {
                    pts.add(x.toInt())
                    pts.add(y.toInt())
                    x += spacing
                }
                y += spacing
            }
        }
        return pts.toIntArray()
    }
}