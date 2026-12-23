package com.longmaotrans.app.core

import org.json.JSONObject
import java.io.IOException
import java.util.Locale

data class PackFileEntry(
    val path: String,
    val kind: String,
    val target: String,
    val destName: String,
    val size: Long,
    val sha256: String
)

data class PackManifest(
    val schema: Int,
    val packId: String,
    val displayName: String,
    val packVersion: String,
    val files: List<PackFileEntry>
)

/**
 * 离线模型包清单解析与校验（纯逻辑，不依赖 Android，便于 JVM 单测）。
 * 规则：schema=1；appVariants 含 "longmao"；文件路径安全且不重复；目标目录仅 models/ocr；
 * 每个文件给出有效大小与 64 位十六进制 SHA-256；必须包含 translation/ocr_det/ocr_rec/ocr_dict。
 */
object PackManifestParser {
    const val SUPPORTED_SCHEMA = 1
    const val PACK_APP_ID = "longmao"
    val REQUIRED_KINDS = listOf("translation", "ocr_det", "ocr_rec", "ocr_dict")
    val ALLOWED_TARGETS = setOf("models", "ocr")

    @Throws(IOException::class)
    fun parse(json: String): PackManifest {
        val m = try {
            JSONObject(json)
        } catch (t: Throwable) {
            throw IOException("manifest.json 不是有效的 JSON")
        }
        val schema = m.optInt("schema", 0)
        if (schema != SUPPORTED_SCHEMA) {
            throw IOException("不支持的模型包版本 schema=$schema")
        }
        val variants = m.optJSONArray("appVariants")
        var variantOk = false
        if (variants != null) {
            for (i in 0 until variants.length()) {
                if (variants.optString(i) == PACK_APP_ID) {
                    variantOk = true
                    break
                }
            }
        }
        if (!variantOk) {
            throw IOException("模型包不适用于龙猫翻译（需要 $PACK_APP_ID，实际 ${variants ?: "未知"}）")
        }
        val filesArr = m.optJSONArray("files") ?: throw IOException("manifest 缺少 files")
        if (filesArr.length() == 0) throw IOException("manifest 缺少 files")
        val seen = HashSet<String>()
        val files = ArrayList<PackFileEntry>(filesArr.length())
        for (i in 0 until filesArr.length()) {
            val f = filesArr.optJSONObject(i) ?: continue
            val path = f.optString("path").replace('\\', '/')
            if (!isSafePackPath(path)) throw IOException("manifest 文件路径非法：$path")
            if (!seen.add(path)) throw IOException("manifest 文件路径重复：$path")
            val target = f.optString("target")
            if (target !in ALLOWED_TARGETS) throw IOException("模型包包含未知目标目录：$target")
            val destName = path.substring(path.lastIndexOf('/') + 1)
            validateDestName(destName)
            val size = f.optLong("size", -1)
            val sha = f.optString("sha256").lowercase(Locale.ROOT)
            if (size <= 0 || sha.length != 64 || !sha.all { it in '0'..'9' || it in 'a'..'f' }) {
                throw IOException("manifest 文件校验信息无效：$path")
            }
            files.add(PackFileEntry(path, f.optString("kind"), target, destName, size, sha))
        }
        if (files.isEmpty()) throw IOException("模型包中没有模型文件")
        val kinds = files.map { it.kind }.toSet()
        val missing = REQUIRED_KINDS.filter { it !in kinds }
        if (missing.isNotEmpty()) {
            throw IOException("模型包缺少必要模型：${missing.joinToString("、")}")
        }
        return PackManifest(
            schema = schema,
            packId = m.optString("packId", ""),
            displayName = m.optString("displayName", "离线模型包").ifBlank { "离线模型包" },
            packVersion = m.optString("packVersion", ""),
            files = files
        )
    }

    fun isSafePackPath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.contains("..") || path.contains("//")) return false
        if (path.length > 200) return false
        return path.matches(Regex("^[A-Za-z0-9_.\\-/]+$"))
    }

    @Throws(IOException::class)
    fun validateDestName(name: String) {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) {
            throw IOException("非法的模型文件名：$name")
        }
    }
}
