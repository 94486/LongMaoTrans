package com.longmaotrans.app.core

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * 离线模型包（FullPack zip）导入：校验 manifest（见 PackManifestParser）、磁盘空间、
 * 逐文件大小与 SHA-256，全部通过后原子替换。
 */
object ModelPackImporter {
    data class Progress(val copied: Long, val total: Long, val message: String)

    class ImportCancelledException(message: String = "已取消导入") : Exception(message)

    private class PackFile(val entry: PackFileEntry) {
        var verified = false
        lateinit var dst: File
        lateinit var tmp: File
    }

    fun import(
        context: Context,
        uri: Uri,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Progress) -> Unit
    ): String {
        val all = LinkedHashMap<String, PackFile>()
        val active = ArrayList<PackFile>()
        var commitStarted = false
        try {
            if (cancelFlag.get()) throw ImportCancelledException()
            val raw = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取模型包文件")
            var packName = "离线模型包"
            var installBytes = 0L
            ZipInputStream(BufferedInputStream(raw)).use { zis ->
                val first = zis.nextEntry
                if (first == null || first.name.replace('\\', '/') != "manifest.json") {
                    throw IOException("模型包格式不正确：根目录缺少 manifest.json（请使用龙猫翻译的完整模型包）")
                }
                val manifest = PackManifestParser.parse(readZipText(zis, 2 * 1024 * 1024))
                zis.closeEntry()
                if (cancelFlag.get()) throw ImportCancelledException()
                packName = manifest.displayName
                for (entry in manifest.files) {
                    val pf = PackFile(entry)
                    pf.dst = targetFile(context, entry.target, entry.destName)
                    pf.tmp = File(pf.dst.parentFile, "${entry.destName}.packpart")
                    active.add(pf)
                    installBytes += entry.size
                    all[entry.path] = pf
                }
                val required = installBytes + 32_000_000L
                val usable = (context.getExternalFilesDir(null) ?: context.filesDir).usableSpace
                if (usable in 1 until required) {
                    throw IOException(
                        "存储空间不足：导入约需 ${required / 1_000_000} MB，当前可用 ${usable / 1_000_000} MB"
                    )
                }
                onProgress(Progress(0, installBytes, "正在校验并导入…"))
                var copied = 0L
                var lastEmit = 0L
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val entry: ZipEntry = zis.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    if (name == "manifest.json") {
                        zis.closeEntry()
                        continue
                    }
                    val pf = all[name] ?: throw IOException("模型包包含未声明文件：$name")
                    if (pf.verified) throw IOException("模型包条目重复：$name")
                    val parent = pf.dst.parentFile
                    if (parent != null && !parent.exists()) parent.mkdirs()
                    val md = MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    FileOutputStream(pf.tmp).use { out: OutputStream ->
                        while (true) {
                            if (cancelFlag.get()) throw ImportCancelledException()
                            val n = zis.read(buf)
                            if (n <= 0) break
                            count += n
                            if (count > pf.entry.size) throw IOException("文件超出声明大小：$name")
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 150) {
                                lastEmit = now
                                onProgress(Progress(copied, installBytes, "正在导入 ${pf.entry.destName}…"))
                            }
                        }
                    }
                    if (count != pf.entry.size) throw IOException("文件大小校验失败：$name")
                    if (!hex(md.digest()).equals(pf.entry.sha256, ignoreCase = true)) {
                        throw IOException("SHA-256 校验失败：$name")
                    }
                    pf.verified = true
                    zis.closeEntry()
                }
            }
            for (pf in active) {
                if (!pf.verified) throw IOException("模型包缺少文件：${pf.entry.path}")
            }
            if (cancelFlag.get()) throw ImportCancelledException()
            for (pf in active) {
                if (pf.dst.exists() && !pf.dst.delete()) throw IOException("无法替换已有文件：${pf.entry.destName}")
                if (!pf.tmp.renameTo(pf.dst)) throw IOException("保存文件失败：${pf.dst.absolutePath}")
                commitStarted = true
            }
            onProgress(Progress(installBytes, installBytes, "导入完成"))
            return packName
        } catch (e: Exception) {
            if (!commitStarted) {
                for (pf in active) {
                    try {
                        if (pf.tmp.exists()) pf.tmp.delete()
                    } catch (_: Throwable) {
                    }
                }
            }
            when (e) {
                is ImportCancelledException -> throw e
                is IOException -> throw e
                else -> throw IOException(e.message ?: e.toString())
            }
        }
    }

    private fun targetFile(context: Context, target: String, destName: String): File {
        if (destName.isEmpty() || destName.contains('/') || destName.contains('\\') || destName.contains("..")) {
            throw IOException("非法的模型文件名：$destName")
        }
        return when (target) {
            "models" -> File(ModelStore.modelsRoot(context), destName)
            "ocr" -> File(ModelStore.ocrDir(context), destName)
            else -> throw IOException("模型包包含未知目标目录：$target")
        }
    }

    private fun readZipText(zis: ZipInputStream, maxBytes: Int): String {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            if (bos.size() + n > maxBytes) throw IOException("manifest.json 过大")
            bos.write(buf, 0, n)
        }
        return bos.toString("UTF-8")
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }
}
