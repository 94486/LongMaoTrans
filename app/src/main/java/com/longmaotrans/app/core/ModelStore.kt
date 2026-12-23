package com.longmaotrans.app.core

import android.content.Context
import java.io.File
import java.io.FileInputStream

object ModelStore {
    const val TRANS_MODEL_NAME = "VoxNexus-MT-0.6B-Q4_0.gguf"
    const val OCR_DET_NAME = "PP-OCRv6_det_small.onnx"
    const val OCR_REC_NAME = "PP-OCRv6_rec_small.onnx"
    const val OCR_DICT_NAME = "ppocrv6_dict.txt"
    const val OCR_CLS_NAME = "ch_ppocr_mobile_v2.0_cls_mobile.onnx"

    const val TRANS_MIN_SIZE = 100_000_000L
    const val OCR_DET_MIN_SIZE = 5_000_000L
    const val OCR_REC_MIN_SIZE = 10_000_000L
    const val OCR_DICT_MIN_SIZE = 10_000L

    fun modelsRoot(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "models").apply { mkdirs() }
    }

    fun ocrDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "ocr").apply { mkdirs() }
    }

    fun translationModel(context: Context): File? {
        val preferred = File(modelsRoot(context), TRANS_MODEL_NAME)
        if (preferred.isFile && preferred.length() >= TRANS_MIN_SIZE) return preferred
        return modelsRoot(context).listFiles()
            ?.filter { it.isFile && it.name.lowercase().endsWith(".gguf") && it.length() >= TRANS_MIN_SIZE }
            ?.maxByOrNull { it.length() }
    }

    fun ocrDet(context: Context) = File(ocrDir(context), OCR_DET_NAME)
    fun ocrRec(context: Context) = File(ocrDir(context), OCR_REC_NAME)
    fun ocrDict(context: Context) = File(ocrDir(context), OCR_DICT_NAME)
    fun ocrCls(context: Context) = File(ocrDir(context), OCR_CLS_NAME)

    fun isTranslationReady(context: Context): Boolean {
        val f = translationModel(context) ?: return false
        return hasGgufMagic(f)
    }

    fun isOcrReady(context: Context): Boolean {
        val det = ocrDet(context)
        val rec = ocrRec(context)
        val dict = ocrDict(context)
        return det.isFile && det.length() >= OCR_DET_MIN_SIZE &&
            rec.isFile && rec.length() >= OCR_REC_MIN_SIZE &&
            dict.isFile && dict.length() >= OCR_DICT_MIN_SIZE
    }

    fun isReady(context: Context): Boolean = isTranslationReady(context) && isOcrReady(context)

    fun hasGgufMagic(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val buf = ByteArray(4)
                if (input.read(buf) != 4) return false
                buf[0] == 'G'.code.toByte() && buf[1] == 'G'.code.toByte() &&
                    buf[2] == 'U'.code.toByte() && buf[3] == 'F'.code.toByte()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun totalModelBytes(context: Context): Long {
        var total = 0L
        translationModel(context)?.let { total += it.length() }
        listOf(ocrDet(context), ocrRec(context), ocrDict(context), ocrCls(context)).forEach {
            if (it.isFile) total += it.length()
        }
        return total
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> String.format(java.util.Locale.US, "%.0f MB", bytes / 1_000_000.0)
        bytes >= 1_000L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }
}
