package com.silentexec.android

import com.silentexec.android.core.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun testAll9CatalogEntriesHaveValidHttpsGgufUrlsAndMetadata() {
        assertEquals(11, ModelCatalog.ENTRIES.size)
        for (entry in ModelCatalog.ENTRIES) {
            assertTrue("Expected HTTPS URL for ${entry.id}", entry.downloadUrl.startsWith("https://huggingface.co/"))
            assertTrue(
                "Expected .gguf or .litertlm extension for ${entry.id}",
                entry.filename.endsWith(".gguf") || entry.filename.endsWith(".litertlm")
            )
            assertTrue("Expected positive sizeBytes for ${entry.id}", entry.sizeBytes > 100_000_000L)
            assertTrue("Expected context >= 4096 for ${entry.id}", entry.contextLength >= 4096)
            assertTrue("Expected badges for ${entry.id}", entry.badges.isNotEmpty())
        }
        assertNotNull(ModelCatalog.findByFilename("Qwen3.5-2B-Q4_K_M.gguf"))
        assertNotNull(ModelCatalog.findByFilename("gemma-4-E2B-it-Q4_K_M.gguf"))
        assertNotNull(ModelCatalog.findByFilename("Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm"))
        assertNotNull(ModelCatalog.findByFilename("Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"))
    }

    @Test
    fun testHuggingFaceSearchAndTreeParsing() {
        val searchJson = """
            [
              {"id":"unsloth/Qwen3.5-2B-GGUF","downloads":50000,"likes":420},
              {"id":"LiquidAI/LFM3-1.7B-GGUF","downloads":12000,"likes":110}
            ]
        """.trimIndent()
        val repos = ModelCatalog.parseHuggingFaceSearchJson(searchJson)
        assertEquals(2, repos.size)
        assertEquals("unsloth/Qwen3.5-2B-GGUF", repos[0].repoId)

        val treeJson = """
            [
              {"type":"file","path":"README.md","size":1024},
              {"type":"file","path":"Qwen3.5-2B-Q4_K_M.gguf","size":1374389534},
              {"type":"file","path":"Qwen3.5-2B-Q8_0.gguf","size":2200000000}
            ]
        """.trimIndent()
        val files = ModelCatalog.parseHuggingFaceGgufTree("unsloth/Qwen3.5-2B-GGUF", treeJson)
        assertEquals(2, files.size)
        assertEquals("Qwen3.5-2B-Q4_K_M.gguf", files[0].filename)
        assertTrue(files[0].downloadUrl.contains("/resolve/main/Qwen3.5-2B-Q4_K_M.gguf"))
    }
}
