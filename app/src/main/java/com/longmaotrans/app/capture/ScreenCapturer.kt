package com.longmaotrans.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display

import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong

/**
 * MediaProjection + VirtualDisplay + ImageReader 持续镜像。
 * - 提供最新帧的同步抓取（Bitmap）与原始 Image 访问（自动模式探针采样）
 * - 自动处理旋转 / 分辨率变化（复用同一个 VirtualDisplay，先换 Surface 再 resize）
 * - 不依赖 FLAG_SECURE 排除自家窗口（小米/HyperOS 会因此拦截录屏），由上层隐藏窗口后抓干净帧
 */
class ScreenCapturer(private val context: Context) {
    interface Listener {
        fun onProjectionStopped()
        fun onCapturedSizeChanged(width: Int, height: Int)
    }

    private val thread = HandlerThread("LongMaoCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val density = context.resources.configuration.densityDpi
    private val cacheLock = Any()

    @Volatile
    private var projection: MediaProjection? = null

    @Volatile
    private var reader: ImageReader? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var released = false

    @Volatile
    private var listener: Listener? = null

    private var lastClean: Bitmap? = null
    private val frameSeq = AtomicLong(0)
    @Volatile
    private var hideRequestedNs: Long = 0L

    @Volatile
    var frameWidth: Int = 0
        private set

    @Volatile
    var frameHeight: Int = 0
        private set

    val isActive: Boolean
        get() = !released && virtualDisplay != null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            released = true
            handler.post { listener?.onProjectionStopped() }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            handler.post { resizeInternal(width, height) }
        }
    }

    fun start(mediaProjection: MediaProjection, listener: Listener): Pair<Int, Int> {
        this.listener = listener
        val (w, h) = realDisplaySize()
        projection = mediaProjection
        mediaProjection.registerCallback(projectionCallback, handler)
        val r = newReader(w, h)
        reader = r
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "LongMaoCapture", w, h, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, handler
        )
        frameWidth = w
        frameHeight = h
        return w to h
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ frameSeq.incrementAndGet() }, handler)
        }

    private fun resizeInternal(w: Int, h: Int) {
        if (released || w <= 0 || h <= 0) return
        if (w == frameWidth && h == frameHeight) return
        val vd = virtualDisplay ?: return
        val old = reader
        val newReader = try {
            newReader(w, h)
        } catch (_: Throwable) {
            return
        }
        try {
            // API 34+ 每个 token 仅允许一个 VirtualDisplay：先换 Surface 再 resize
            vd.surface = newReader.surface
            vd.resize(w, h, density)
        } catch (_: Throwable) {
            try {
                old?.let {
                    vd.surface = it.surface
                    vd.resize(frameWidth, frameHeight, density)
                }
            } catch (_: Throwable) {
            }
            try {
                newReader.close()
            } catch (_: Throwable) {
            }
            return
        }
        reader = newReader
        frameWidth = w
        frameHeight = h
        try {
            old?.close()
        } catch (_: Throwable) {
        }
        listener?.onCapturedSizeChanged(w, h)
    }

    fun stop() {
        released = true
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        try {
            reader?.close()
        } catch (_: Throwable) {
        }
        try {
            projection?.unregisterCallback(projectionCallback)
        } catch (_: Throwable) {
        }
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        reader = null
        projection = null
        synchronized(cacheLock) {
            lastClean?.let { if (!it.isRecycled) it.recycle() }
            lastClean = null
        }
        try {
            thread.quitSafely()
        } catch (_: Throwable) {
        }
    }

    fun acquireLatestImageOrNull(): Image? = try {
        reader?.acquireLatestImage()
    } catch (_: Throwable) {
        null
    }

    /** 最近一张干净帧（无自家悬浮窗）的副本；重绘旧译文缺少新帧时用于亮度预补偿。 */
    fun cachedCleanCopy(): Bitmap? {
        synchronized(cacheLock) {
            val c = lastClean
            if (c != null && !c.isRecycled) return c.copy(Bitmap.Config.ARGB_8888, false)
        }
        return null
    }

    /** 内存紧张时释放干净帧缓存（约 25 MB）。 */
    fun trimCache() {
        synchronized(cacheLock) {
            lastClean?.let { if (!it.isRecycled) it.recycle() }
            lastClean = null
        }
    }

    /** 在隐藏自家悬浮窗之前调用：记录隐藏请求时间，用于挑选隐藏之后合成的新帧。 */
    fun markOverlaysHidden() {
        hideRequestedNs = System.nanoTime()
    }

    /**
     * 抓一帧干净画面（上层已隐藏自家悬浮窗后调用）。
     * 给合成器 ~90ms 让隐藏生效，然后优先挑选隐藏之后产生的新帧；
     * 若只有隐藏前的旧帧，临时兜底使用但不写入缓存；完全没有可用帧时返回上一张干净帧副本。
     */
    suspend fun grabCleanFrame(settleMs: Long = 90, timeoutMs: Long = 280): Bitmap? {
        if (released) return null
        val reqNs = hideRequestedNs
        val t0 = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - t0 < settleMs) {
            delay(10)
        }
        var fallback: Image? = null
        var chosen: Image? = null
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val img = acquireLatestImageOrNull()
            if (img != null) {
                val ts = try {
                    img.timestamp
                } catch (_: Throwable) {
                    0L
                }
                val fresh = reqNs <= 0L || ts <= 0L || ts >= reqNs
                if (fresh) {
                    chosen = img
                    break
                } else {
                    if (fallback != null) {
                        try {
                            fallback.close()
                        } catch (_: Throwable) {
                        }
                    }
                    fallback = img
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            delay(10)
        }
        val img = chosen ?: fallback
        if (chosen == null) {
            android.util.Log.i("LongMaoTrans", "grabFrame fallback=${fallback != null} (no fresh frame after hide)")
        }
        if (img != null) {
            val bmp = try {
                imageToBitmap(img)
            } finally {
                try {
                    img.close()
                } catch (_: Throwable) {
                }
            }
            if (bmp != null) {
                if (chosen != null) {
                    synchronized(cacheLock) {
                        lastClean?.let { if (!it.isRecycled) it.recycle() }
                        lastClean = bmp
                    }
                    return bmp.copy(Bitmap.Config.ARGB_8888, false)
                }
                return bmp
            }
        }
        synchronized(cacheLock) {
            val c = lastClean
            if (c != null && !c.isRecycled) return c.copy(Bitmap.Config.ARGB_8888, false)
        }
        return null
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val rowPadding = rowStride - pixelStride * width
            val bmpWidth = width + if (pixelStride > 0) rowPadding / pixelStride else 0
            val bmp = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)
            if (bmpWidth != width) {
                val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                bmp.recycle()
                cropped
            } else {
                bmp
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun realDisplaySize(): Pair<Int, Int> {
        return try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            val p = Point()
            display.getRealSize(p)
            if (p.x > 0 && p.y > 0) p.x to p.y else fallbackSize()
        } catch (_: Throwable) {
            fallbackSize()
        }
    }

    private fun fallbackSize(): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }
}
