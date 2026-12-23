package com.hytrans.app

/**
 * 预编译 libppocr_jni.so 的 JNI 导出符号为 Java_com_hytrans_app_OcrEngine_*，
 * 因此必须保留此包名与类名作为桥接；请勿重命名或移动。
 */
internal object OcrEngine {
    init {
        System.loadLibrary("ppocr_jni")
    }

    external fun nativeInit(detPath: String, recPath: String, dictPath: String, clsPath: String, threads: Int): String
    external fun nativeRecognize(rgb: ByteArray, width: Int, height: Int): String
    external fun nativeRelease()
}
