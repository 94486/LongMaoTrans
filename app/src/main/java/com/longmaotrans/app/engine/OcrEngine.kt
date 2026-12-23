package com.longmaotrans.app.engine

/**
 * PP-OCRv6 small（RapidOCRLite 纯 C++ 引擎）封装。
 * 输入 RGB 紧凑字节数组；返回 JSON：{ok, error, lines:[{text, confidence, x, y, w, h}]}。
 */
object OcrEngine {
    // 实际 JNI 符号在预编译 libppocr_jni.so 中是 Java_com_hytrans_app_OcrEngine_*，
    // 通过 com.hytrans.app.OcrEngine 桥接类调用（见该文件说明）。
    private val bridge get() = com.hytrans.app.OcrEngine

    @Volatile
    private var ready = false

    @Volatile
    var lastError: String = ""
        private set

    @Synchronized
    fun init(detPath: String, recPath: String, dictPath: String, clsPath: String?, threads: Int = 4): String {
        if (ready) return ""
        val err = try {
            bridge.nativeInit(detPath, recPath, dictPath, clsPath ?: "", threads.coerceIn(1, 8))
        } catch (t: Throwable) {
            t.message ?: t.toString()
        }
        if (err.isEmpty()) {
            ready = true
            lastError = ""
        } else {
            lastError = err
        }
        return err
    }

    @Synchronized
    fun recognize(rgb: ByteArray, width: Int, height: Int): String {
        if (!ready) return "{\"ok\":false,\"lines\":[],\"error\":\"OCR 模型尚未加载\"}"
        return bridge.nativeRecognize(rgb, width, height)
    }

    @Synchronized
    fun reset() {
        try {
            bridge.nativeRelease()
        } catch (_: Throwable) {
        }
        ready = false
        lastError = ""
    }

    val isReady: Boolean
        get() = ready
}
