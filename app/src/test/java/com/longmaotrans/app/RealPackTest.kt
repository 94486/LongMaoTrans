package com.longmaotrans.app

import com.longmaotrans.app.core.PackManifestParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/** 对真实生成的离线模型包做结构校验（不重复哈希大文件，哈希由 build-model-pack.py 自检）。 */
class RealPackTest {
    private fun findPack(): File? {
        val dirs = listOf(File("../resources/packs"), File("resources/packs"), File("../../resources/packs"))
        for (d in dirs) {
            if (d.isDirectory) {
                val f = d.listFiles()?.firstOrNull { it.name.startsWith("LongMaoTrans-FullPack-") && it.name.endsWith(".zip") }
                if (f != null) return f
            }
        }
        return null
    }

    @Test
    fun realPackStructureIsValid() {
        val pack = findPack()
        assumeTrue("model pack not built, skip", pack != null)
        ZipFile(pack!!).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toList()
            assertEquals("manifest.json", names.first())
            val manifest = PackManifestParser.parse(zf.getInputStream(zf.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8))
            assertEquals("longmao-full", manifest.packId)
            assertEquals("1.0.0", manifest.packVersion)
            val declared = manifest.files.map { it.path }
            assertEquals(declared.toSet() + "manifest.json", names.toSet())
            for (f in manifest.files) {
                val entry = zf.getEntry(f.path)
                assertTrue("entry size mismatch: ${f.path}", entry.size == f.size)
            }
        }
    }
}
