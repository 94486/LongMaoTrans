package com.longmaotrans.app

import com.longmaotrans.app.core.PackManifestParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class PackManifestTest {
    private val goodSha = "a".repeat(64)

    private fun file(
        path: String = "models/m.gguf",
        kind: String = "translation",
        target: String = "models",
        size: Long = 123L,
        sha: String = goodSha
    ): JSONObject = JSONObject()
        .put("path", path)
        .put("kind", kind)
        .put("target", target)
        .put("size", size)
        .put("sha256", sha)

    private fun defaultFiles(): List<JSONObject> = listOf(
        file("models/VoxNexus-MT-0.6B-Q4_0.gguf", "translation", "models", 362850848L),
        file("ocr/PP-OCRv6_det_small.onnx", "ocr_det", "ocr", 9929594L),
        file("ocr/PP-OCRv6_rec_small.onnx", "ocr_rec", "ocr", 21234383L),
        file("ocr/ppocrv6_dict.txt", "ocr_dict", "ocr", 74949L),
        file("ocr/ch_ppocr_mobile_v2.0_cls_mobile.onnx", "ocr_cls", "ocr", 585532L)
    )

    private fun manifest(
        files: List<JSONObject> = defaultFiles(),
        variants: List<String> = listOf("longmao"),
        schema: Int = 1
    ): String {
        val arr = JSONArray()
        files.forEach { arr.put(it) }
        val v = JSONArray()
        variants.forEach { v.put(it) }
        return JSONObject()
            .put("schema", schema)
            .put("packId", "longmao-full")
            .put("displayName", "测试包")
            .put("packVersion", "1.0.0")
            .put("appVariants", v)
            .put("files", arr)
            .toString()
    }

    private fun expectFail(json: String, contains: String) {
        try {
            PackManifestParser.parse(json)
            fail("expected IOException containing: $contains")
        } catch (e: IOException) {
            assertTrue("msg=${e.message}", e.message.orEmpty().contains(contains))
        }
    }

    @Test
    fun validManifestParses() {
        val m = PackManifestParser.parse(manifest())
        assertEquals("longmao-full", m.packId)
        assertEquals("测试包", m.displayName)
        assertEquals(5, m.files.size)
        assertEquals("VoxNexus-MT-0.6B-Q4_0.gguf", m.files[0].destName)
        assertEquals("models", m.files[0].target)
        assertEquals(goodSha, m.files[0].sha256)
    }

    @Test
    fun rejectsWrongSchema() {
        expectFail(manifest(schema = 2), "schema")
    }

    @Test
    fun rejectsWrongVariant() {
        expectFail(manifest(variants = listOf("hymt", "voxnexus")), "不适用")
    }

    @Test
    fun rejectsMissingRequiredKind() {
        expectFail(manifest(defaultFiles().filter { it.getString("kind") != "ocr_rec" }), "缺少必要模型")
    }

    @Test
    fun rejectsMissingTranslation() {
        expectFail(manifest(defaultFiles().filter { it.getString("kind") != "translation" }), "缺少必要模型")
    }

    @Test
    fun rejectsUnsafePath() {
        expectFail(manifest(defaultFiles() + file("../evil.gguf", "extra", "models")), "路径非法")
        expectFail(manifest(defaultFiles() + file("/abs/evil.gguf", "extra", "models")), "路径非法")
    }

    @Test
    fun rejectsDuplicatePath() {
        expectFail(manifest(defaultFiles() + file("ocr/ppocrv6_dict.txt", "ocr_dict", "ocr", 74949L)), "重复")
    }

    @Test
    fun rejectsBadShaAndZeroSize() {
        expectFail(manifest(defaultFiles() + file("ocr/x.onnx", "extra", "ocr", 10L, "xyz")), "校验信息无效")
        expectFail(manifest(defaultFiles() + file("ocr/y.onnx", "extra", "ocr", 0L)), "校验信息无效")
    }

    @Test
    fun rejectsUnknownTarget() {
        expectFail(manifest(defaultFiles() + file("other/z.bin", "extra", "other", 10L)), "未知目标目录")
    }

    @Test
    fun rejectsEmptyFiles() {
        expectFail(manifest(emptyList()), "缺少 files")
    }

    @Test
    fun rejectsInvalidJson() {
        expectFail("{not json", "JSON")
    }
}
