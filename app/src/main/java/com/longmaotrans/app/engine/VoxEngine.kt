package com.longmaotrans.app.engine

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import com.longmaotrans.app.core.AppLog
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * VoxNexus-MT-0.6B 本地翻译：常驻 CLI worker 进程池（stdin 一行原文 → stdout 一行译文）。
 * 与 HyTrans 中已验证的 VoxTrans 方案一致；按 源→目标 语言对缓存 worker。
 */
object VoxEngine {

    private class Worker(
        val process: Process,
        val stdin: BufferedWriter,
        val stdoutQueue: java.util.concurrent.LinkedBlockingQueue<String>
    ) {
        @Volatile
        var lastError: String = ""
        var inFlight: Boolean = false
        var hasResponded: Boolean = false
        var lastUsedAt: Long = SystemClock.elapsedRealtime()
    }

    private const val EOF_MARK = "\u0000__VOX_EOF__"
    private const val FIRST_RESPONSE_TIMEOUT_MS = 90_000L
    private const val RESPONSE_TIMEOUT_MS = 30_000L

    private val lock = Any()
    private val workers = LinkedHashMap<String, Worker>()
    private const val CACHE_MAX = 256
    private val translationCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > CACHE_MAX
    }
    private var cacheFingerprint: String = ""
    @Volatile
    private var cacheGeneration: Long = 0L
    private var libDir: String = ""
    private var modelPath: String = ""
    private var logFile: File? = null
    private var workerThreads: Int = 4
    private var maxWorkers: Int = 2

    @Volatile
    private var reaper: ScheduledExecutorService? = null

    fun configure(context: Context, model: File) {
        val newLibDir = context.applicationInfo.nativeLibraryDir
        val newModel = model.absolutePath
        val newThreads = CpuTopology.recommendedThreads()
        val totalMem = try {
            val am = context.getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem
        } catch (_: Throwable) {
            0L
        }
        val newMaxWorkers = CpuTopology.maxWorkers(totalMem)
        val modelFile = File(newModel)
        val newFingerprint = "$newModel|${modelFile.length()}|${modelFile.lastModified()}"
        synchronized(lock) {
            val modelChanged = newModel != modelPath
            val policyChanged = newThreads != workerThreads || newMaxWorkers != maxWorkers
            if ((modelChanged || policyChanged) && workers.isNotEmpty()) stopWorkersLocked()
            if (policyChanged) {
                AppLog.i("vox threads=$newThreads maxWorkers=$newMaxWorkers")
            }
            if (newFingerprint != cacheFingerprint) {
                // 模型文件/路径/修改时间变化 → 译文缓存代际递增，旧缓存全部失效
                cacheFingerprint = newFingerprint
                cacheGeneration++
                synchronized(translationCache) { translationCache.clear() }
            }
            libDir = newLibDir
            modelPath = newModel
            logFile = File(context.filesDir, "voxnexus.log")
            workerThreads = newThreads
            maxWorkers = newMaxWorkers
        }
        ensureReaper()
    }

    private fun ensureReaper() {
        if (reaper != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "vox-reaper").apply { isDaemon = true }
        }
        exec.scheduleWithFixedDelay(
            { reapIdleWorkers() },
            VoxEnginePolicy.REAP_INTERVAL_MS,
            VoxEnginePolicy.REAP_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
        reaper = exec
    }

    private fun stopReaper() {
        try {
            reaper?.shutdownNow()
        } catch (_: Throwable) {
        }
        reaper = null
    }

    /** 空闲超过阈值的 worker 自动回收，释放模型内存。 */
    private fun reapIdleWorkers() {
        try {
            synchronized(lock) {
                if (workers.isEmpty()) return
                val now = SystemClock.elapsedRealtime()
                val it = workers.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    val w = e.value
                    if (VoxEnginePolicy.shouldEvict(w.lastUsedAt, now, w.inFlight)) {
                        try {
                            w.stdin.close()
                        } catch (_: Throwable) {
                        }
                        try {
                            w.process.destroy()
                        } catch (_: Throwable) {
                        }
                        it.remove()
                        AppLog.i("idle worker reaped: ${e.key}")
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun isRunning(): Boolean = synchronized(lock) { workers.isNotEmpty() }

    /** 预启动 worker，让模型在首次翻译前完成加载。 */
    fun prewarm(srcCode: String, tgtCode: String) {
        try {
            synchronized(lock) {
                if (modelPath.isEmpty()) return
                ensureWorkerLocked(Languages.voxCode(srcCode), Languages.voxCode(tgtCode))
            }
        } catch (t: Throwable) {
            AppLog.w("prewarm failed: ${t.message}")
        }
    }

    fun shutdown() {
        stopReaper()
        synchronized(lock) { stopWorkersLocked(waitMs = 150) }
    }

    private fun stopWorkersLocked(waitMs: Long = 600) {
        for (w in workers.values) {
            try {
                w.stdin.close()
            } catch (_: Throwable) {
            }
            try {
                w.process.destroy()
                if (!w.process.waitFor(waitMs, TimeUnit.MILLISECONDS)) w.process.destroyForcibly()
            } catch (_: Throwable) {
                try {
                    w.process.destroyForcibly()
                } catch (_: Throwable) {
                }
            }
        }
        workers.clear()
    }

    private fun ensureWorkerLocked(srcVox: String, tgtVox: String): Worker {
        val key = "$srcVox->$tgtVox"
        val existing = workers[key]
        if (existing != null && existing.process.isAlive) return existing
        if (existing != null) {
            try {
                existing.process.destroyForcibly()
            } catch (_: Throwable) {
            }
            workers.remove(key)
        }
        while (workers.size >= maxWorkers) {
            val it = workers.entries.iterator()
            if (!it.hasNext()) break
            val oldest = it.next()
            try {
                oldest.value.stdin.close()
            } catch (_: Throwable) {
            }
            try {
                oldest.value.process.destroy()
            } catch (_: Throwable) {
            }
            it.remove()
        }
        if (modelPath.isEmpty() || !File(modelPath).isFile) throw IOException("未找到翻译模型文件")
        val bin = File(libDir, "libvoxnexus_cli.so")
        if (!bin.isFile) throw IOException("内置翻译引擎缺失")
        val pb = ProcessBuilder(
            bin.absolutePath, "-m", modelPath,
            "-s", srcVox, "-t", tgtVox,
            "--max-input-tokens", "512", "--max-output-tokens", "512",
            "--threads", workerThreads.toString(),
            "--threads-batch", workerThreads.toString()
        )
        pb.environment()["LD_LIBRARY_PATH"] = libDir
        pb.environment()["GGML_BACKEND_PATH"] = libDir
        val process = pb.start()
        val stdoutQueue = java.util.concurrent.LinkedBlockingQueue<String>()
        val worker = Worker(
            process,
            BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8)),
            stdoutQueue
        )
        val errStream = process.errorStream
        Thread({ drainErr(errStream, worker) }, "vox-err").apply { isDaemon = true }.start()
        Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine()
                        if (line == null) {
                            stdoutQueue.offer(EOF_MARK)
                            break
                        }
                        stdoutQueue.offer(line)
                    }
                }
            } catch (_: Throwable) {
                try {
                    stdoutQueue.offer(EOF_MARK)
                } catch (_: Throwable) {
                }
            }
        }, "vox-out").apply { isDaemon = true }.start()
        workers[key] = worker
        return worker
    }

    /** 内存紧张时立即回收所有空闲翻译 worker（翻译进行中的保留）。 */
    fun trimMemory() {
        try {
            synchronized(lock) {
                if (workers.isEmpty()) return
                val it = workers.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    val w = e.value
                    if (w.inFlight) continue
                    try {
                        w.stdin.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        w.process.destroy()
                    } catch (_: Throwable) {
                    }
                    it.remove()
                    AppLog.i("worker released on trimMemory: ${e.key}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun drainErr(errStream: InputStream, worker: Worker) {
        val log = logFile
        try {
            if (log != null && log.length() > 2L * 1024 * 1024) log.delete()
        } catch (_: Throwable) {
        }
        try {
            BufferedReader(InputStreamReader(errStream, StandardCharsets.UTF_8)).use { reader ->
                val fos = try {
                    log?.let { FileOutputStream(it, true) }
                } catch (_: Throwable) {
                    null
                }
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.contains("error", ignoreCase = true)) worker.lastError = line
                        try {
                            fos?.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                        } catch (_: Throwable) {
                        }
                    }
                } finally {
                    try {
                        fos?.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 单行同步翻译；带响应超时，避免 worker 卡死导致整条流水线永久卡住。 */
    private fun translateLine(line: String, srcVox: String, tgtVox: String): String {
        synchronized(lock) {
            val worker = ensureWorkerLocked(srcVox, tgtVox)
            val key = "$srcVox->$tgtVox"
            worker.lastError = ""
            worker.inFlight = true
            try {
                worker.lastUsedAt = SystemClock.elapsedRealtime()
                try {
                    worker.stdoutQueue.clear()
                    worker.stdin.write(line)
                    worker.stdin.write("\n")
                    worker.stdin.flush()
                } catch (e: IOException) {
                    removeAndDestroyLocked(key, worker)
                    throw IOException("VoxNexus 引擎写入失败：${e.message}")
                }
                val timeoutMs = if (worker.hasResponded) RESPONSE_TIMEOUT_MS else FIRST_RESPONSE_TIMEOUT_MS
                val out = try {
                    worker.stdoutQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    removeAndDestroyLocked(key, worker)
                    throw IOException("VoxNexus 翻译被中断")
                }
                if (out == null) {
                    removeAndDestroyLocked(key, worker)
                    throw IOException("VoxNexus 翻译超时（${timeoutMs / 1000} 秒），已重启引擎")
                }
                if (out == EOF_MARK || (out.isEmpty() && line.isNotEmpty())) {
                    Thread.sleep(60)
                    val err = worker.lastError
                    removeAndDestroyLocked(key, worker)
                    throw IOException(
                        when {
                            err.isNotEmpty() -> err
                            out == EOF_MARK -> "VoxNexus 引擎已退出"
                            else -> "VoxNexus 翻译失败"
                        }
                    )
                }
                worker.hasResponded = true
                return out
            } finally {
                worker.inFlight = false
                worker.lastUsedAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun removeAndDestroyLocked(key: String, worker: Worker) {
        workers.remove(key)
        try {
            worker.stdin.close()
        } catch (_: Throwable) {
        }
        safeDestroy(worker.process)
    }

    private fun safeDestroy(p: Process) {
        try {
            p.destroyForcibly()
        } catch (_: Throwable) {
        }
    }

    private val TOO_LONG = Regex("too long|token|length|exceed|长度|过长|超过", RegexOption.IGNORE_CASE)

    /**
     * 多行文本翻译：逐行按标点切成 ≤120 字符片段，错误“过长”自动二分重试，
     * 目标为中日韩时片段直接拼接，否则以空格拼接。
     */
    fun translateText(text: String, srcCode: String, tgtCode: String): String {
        val srcVox = Languages.voxCode(srcCode)
        val tgtVox = Languages.voxCode(tgtCode)
        val join = if (Languages.joinWithoutSpace(tgtCode)) "" else " "
        val lines = text.replace("\r\n", "\n").replace('\r', '\n')
            .split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val outLines = ArrayList<String>(lines.size)
        for (line in lines) {
            val pieces = splitVoxLine(line)
            val sb = StringBuilder()
            for ((i, piece) in pieces.withIndex()) {
                val translated = callWithSplit(piece, srcVox, tgtVox, join)
                if (i > 0) sb.append(join)
                sb.append(translated)
            }
            outLines.add(sb.toString().trim())
        }
        return outLines.joinToString("\n")
    }

    /** 引擎进程被系统回收/管道断开等非「过长」错误自动重建 worker 重试一次。 */
    private fun translateLineWithRetry(piece: String, srcVox: String, tgtVox: String): String {
        return try {
            translateLine(piece, srcVox, tgtVox)
        } catch (e: IOException) {
            val msg = e.message ?: ""
            if (TOO_LONG.containsMatchIn(msg)) throw e
            AppLog.w("vox worker retry after error: $msg")
            translateLine(piece, srcVox, tgtVox)
        }
    }

    private fun callWithSplit(piece: String, srcVox: String, tgtVox: String, join: String): String {
        val key = "$cacheGeneration|$srcVox|$tgtVox|$piece"
        synchronized(translationCache) { translationCache[key] }?.let { return it }
        val result = try {
            translateLineWithRetry(piece, srcVox, tgtVox)
        } catch (e: IOException) {
            val msg = e.message ?: ""
            if (TOO_LONG.containsMatchIn(msg) && piece.length > 24) {
                val mid = piece.length / 2
                val a = callWithSplit(piece.substring(0, mid), srcVox, tgtVox, join)
                val b = callWithSplit(piece.substring(mid), srcVox, tgtVox, join)
                return (a + join + b).trim()
            }
            throw e
        }
        val cleaned = result.replace(Regex("[\\r\\n]+"), " ").trim()
        if (cleaned.isNotEmpty()) synchronized(translationCache) { translationCache[key] = cleaned }
        return cleaned
    }

    /**
     * 长行断句切分：优先在引号/括号外的句末标点（。！？；… 等）处切开，
     * 其次才选逗号/冒号/空白；同时跳过引号括号内部，避免把一句拆成两半。
     */
    fun splitVoxLine(line: String, maxLen: Int = 120): List<String> {
        val out = ArrayList<String>()
        var rest = line.trim()
        if (rest.isEmpty()) return out
        val limitLen = maxOf(8, maxLen)
        val strong = "。！？!?；;…"
        val weak = "，,、：:"
        val closers = "」』）】》〉”’"
        val openers = "（「『【《〈“([{"
        while (rest.length > limitLen) {
            var lastStrong = -1
            var lastWeak = -1
            var depth = 0
            var i = 0
            while (i < limitLen) {
                val c = rest[i]
                if (openers.indexOf(c) >= 0) depth++
                else if (closers.indexOf(c) >= 0 || c == ')' || c == ']' || c == '}') {
                    if (depth > 0) depth--
                }
                val after = i + 1
                if (after >= 12 && depth == 0) {
                    val isStrong = strong.indexOf(c) >= 0 || (c == '.' && isSentenceDot(rest, after, closers))
                    val isWeak = !isStrong && (weak.indexOf(c) >= 0 || c.isWhitespace())
                    if (isStrong) {
                        var cut = after
                        while (cut < limitLen && cut < rest.length &&
                            (strong.indexOf(rest[cut]) >= 0 || closers.indexOf(rest[cut]) >= 0)
                        ) cut++
                        lastStrong = cut
                    } else if (isWeak) {
                        lastWeak = after
                    }
                }
                i++
            }
            val cut = when {
                lastStrong >= 12 -> lastStrong
                lastWeak >= 12 -> lastWeak
                else -> {
                    var c0 = limitLen
                    if (c0 < rest.length) {
                        if (rest[c0 - 1].isHighSurrogate() && rest[c0].isLowSurrogate()) c0--
                        if (c0 > 12 && isAsciiWord(rest[c0 - 1]) && isAsciiWord(rest[c0])) {
                            var k = c0
                            while (k > 12 && isAsciiWord(rest[k - 1])) k--
                            if (k > 12) c0 = k
                        }
                    }
                    while (c0 > 12 && openers.indexOf(rest[c0 - 1]) >= 0) c0--
                    c0
                }
            }
            val safeCut = cut.coerceAtLeast(1)
            val head = rest.substring(0, safeCut).trim()
            if (head.isNotEmpty()) out.add(head)
            rest = rest.substring(safeCut).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    private fun isSentenceDot(text: String, after: Int, closers: String): Boolean {
        if (after >= text.length) return true
        val next = text[after]
        return next.isWhitespace() || closers.indexOf(next) >= 0 || next == '"' || next == '\'' || next == ')'
    }

    private fun isAsciiWord(c: Char): Boolean =
        c.code < 128 && (c.isLetterOrDigit() || c == '\'' || c == '-' || c == '_')
}
