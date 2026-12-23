package com.longmaotrans.app.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.longmaotrans.app.engine.CpuTopology
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地诊断：崩溃标记（crash_last.txt）、异常退出标记（run.marker）识别，
 * 以及一键导出的诊断报告（设备/CPU/内存/设置/模型/日志尾部），全部保存在本机。
 */
object Diagnostics {
    private const val CRASH_FILE = "crash_last.txt"
    private const val RUN_FILE = "run.marker"
    private const val APP_LOG_TAIL = 200
    private const val VOX_LOG_TAIL = 60

    fun crashMarker(context: Context): File = File(context.filesDir, CRASH_FILE)
    fun runMarker(context: Context): File = File(context.filesDir, RUN_FILE)

    fun readCrashMarker(context: Context): String? = try {
        val f = crashMarker(context)
        if (f.isFile) f.readText().takeIf { it.isNotBlank() } else null
    } catch (_: Throwable) {
        null
    }

    fun clearCrashMarker(context: Context) {
        try {
            crashMarker(context).delete()
        } catch (_: Throwable) {
        }
    }

    fun hasAbnormalRunMarker(context: Context, serviceRunning: Boolean): Boolean =
        !serviceRunning && runMarker(context).isFile

    fun clearRunMarker(context: Context) {
        try {
            runMarker(context).delete()
        } catch (_: Throwable) {
        }
    }

    fun buildReport(context: Context, serviceRunning: Boolean): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val ver = try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "${pi.versionName} (${pi.versionCode})"
        } catch (_: Throwable) {
            "unknown"
        }
        val freqs = CpuTopology.readCpuMaxFreqs()
        val sum = CpuTopology.summarize(freqs)
        val am = try {
            context.getSystemService(ActivityManager::class.java)
        } catch (_: Throwable) {
            null
        }
        val mi = ActivityManager.MemoryInfo()
        try {
            am?.getMemoryInfo(mi)
        } catch (_: Throwable) {
        }
        val totalMem = mi.totalMem
        val workers = CpuTopology.maxWorkers(totalMem)
        val rt = Runtime.getRuntime()
        val settings = SettingsStore(context)
        val report = StringBuilder()
        report.appendLine("LongMaoTrans 诊断报告")
        report.appendLine("导出时间: $now")
        report.appendLine("版本: $ver")
        report.appendLine()
        report.appendLine("【设备】")
        report.appendLine("型号: ${Build.MANUFACTURER} ${Build.MODEL}")
        report.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        report.appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Build.SOC_MANUFACTURER ?: "", Build.SOC_MODEL ?: "").filter { it.isNotBlank() }.joinToString(" ")
        } else {
            Build.HARDWARE ?: ""
        }
        report.appendLine("SoC: $soc")
        report.appendLine("屏幕: ${context.resources.displayMetrics.widthPixels}x${context.resources.displayMetrics.heightPixels} @ ${context.resources.displayMetrics.densityDpi}dpi")
        report.appendLine()
        report.appendLine("【CPU / 内存】")
        report.appendLine("核心: ${sum.totalCores}（大核 ${sum.bigCores}）→ 翻译线程 ${sum.threads}")
        if (freqs.isNotEmpty()) {
            report.appendLine("最高频率(kHz): ${freqs.joinToString(", ")}")
        }
        report.appendLine("内存 worker 上限: $workers")
        report.appendLine(
            String.format(
                Locale.US,
                "设备内存: 总 %.2f GB / 可用 %.2f GB / lowMemory=%s",
                totalMem / 1e9, mi.availMem / 1e9, mi.lowMemory
            )
        )
        report.appendLine(
            String.format(
                Locale.US,
                "JVM 堆: max %d MB / total %d MB / free %d MB",
                rt.maxMemory() / 1048576, rt.totalMemory() / 1048576, rt.freeMemory() / 1048576
            )
        )
        report.appendLine()
        report.appendLine("【运行状态】")
        report.appendLine("FloatingService.isRunning: $serviceRunning")
        val runM = runMarker(context)
        report.appendLine("run.marker 存在: ${runM.isFile}${if (runM.isFile) " (${runM.readText().trim().replace('\n', ' ')})" else ""}")
        val crashM = crashMarker(context)
        report.appendLine("crash_last.txt 存在: ${crashM.isFile}")
        report.appendLine()
        report.appendLine("【当前设置】")
        report.appendLine("工作模式: ${settings.workMode} / 触发: ${settings.triggerMode} / 显示: ${settings.displayStyle}")
        report.appendLine("源语言: ${settings.sourceLang} / 目标: ${settings.targetLang} / 上次源语言: ${settings.lastSourceLang}")
        report.appendLine("OCR 质量: ${settings.ocrQuality} / 字号: ${settings.fontSizeMode} / 显示原文: ${settings.showOriginal}")
        report.appendLine("自动停稳: ${settings.autoSettleMs}ms / 自定义区域: ${settings.regionNorm != null}")
        report.appendLine()
        report.appendLine("【离线模型】")
        report.appendLine("isReady: ${ModelStore.isReady(context)} / 翻译就绪: ${ModelStore.isTranslationReady(context)} / OCR 就绪: ${ModelStore.isOcrReady(context)}")
        report.appendLine("总大小: ${ModelStore.formatSize(ModelStore.totalModelBytes(context))}")
        report.appendLine("翻译模型: ${ModelStore.translationModel(context)?.absolutePath ?: "未找到"}")
        report.appendLine()
        val crash = readCrashMarker(context)
        if (crash != null) {
            report.appendLine("【最近一次未捕获异常】")
            report.appendLine(crash.trim())
            report.appendLine()
        }
        val appLogTail = tailLines(File(context.filesDir, "app.log"), APP_LOG_TAIL)
        report.appendLine("【app.log 最近 $APP_LOG_TAIL 行】")
        report.appendLine(appLogTail.ifEmpty { "(无日志)" })
        val voxTail = tailLines(File(context.filesDir, "voxnexus.log"), VOX_LOG_TAIL)
        report.appendLine()
        report.appendLine("【voxnexus.log 最近 $VOX_LOG_TAIL 行】")
        report.appendLine(voxTail.ifEmpty { "(无日志)" })
        return report.toString()
    }

    fun exportReport(context: Context, serviceRunning: Boolean): File? {
        val dir = context.getExternalFilesDir("diagnostics") ?: File(context.filesDir, "diagnostics")
        if (!dir.exists() && !dir.mkdirs()) return null
        val name = "longmao-diagnostics-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"
        val file = File(dir, name)
        file.writeText(buildReport(context, serviceRunning))
        return file
    }

    private fun tailLines(file: File, maxLines: Int): String {
        if (!file.isFile) return ""
        return try {
            val lines = file.readLines()
            lines.takeLast(maxLines).joinToString("\n")
        } catch (_: Throwable) {
            ""
        }
    }
}
