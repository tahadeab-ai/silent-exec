package com.silentexec.android

import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun testCatalogEntriesHaveValidHttpsGgufUrlsAndMetadata() {
        assertEquals(12, ModelCatalog.ENTRIES.size)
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
    fun araReasonHasVerifiedMetadataAndChatOnlyIdentity() {
        val entry = requireNotNull(ModelCatalog.findByFilename("Qwen3-1.7B.Q4_K_M.gguf"))
        assertEquals("tahadhiab/ara-reason-qwen3-1.7b-grpo", entry.repoId)
        assertEquals(1_107_415_360L, entry.sizeBytes)
        assertEquals(
            "36f871c22bee5e7ad8d5bf9ef2baae8c3ad8414166a5b9f4db41faf77cb6cd89",
            entry.toModelReleaseItem().expectedSha256
        )
        assertTrue(ModelCatalog.ENTRIES.filterNot { it.id == entry.id }.all { it.expectedSha256 == null })
        assertTrue("Chat Only" in entry.badges)
        assertTrue("Apache-2.0" in entry.badges)
        assertTrue(ModelCatalog.isAraReasonGguf(entry.filename.uppercase()))
        assertTrue(ModelCatalog.isAraReasonGguf("Qwen3-1.7B.Q8_0.gguf"))
        assertTrue(ModelCatalog.isAraReasonGguf("ara-reason-qwen3-1.7b-grpo-Q8_0.gguf"))
        assertTrue(!ModelCatalog.isAraReasonGguf("Qwen3.5-2B-Q4_K_M.gguf"))
        assertTrue(!ModelCatalog.isAraReasonGguf("Qwen3-1.7B.Q4_K_M.gguf.bak"))
        assertTrue(!ModelCatalog.isAraReasonGguf("ara-reason-qwen3-1.7b-grpo-Q4_K_M.gguf.bak"))
    }

    @Test
    fun araReasonRejectsBothAgentInferencePathsBeforeLoadingWeights() {
        val filenames = listOf(
            ModelCatalog.ARA_REASON_FILENAME,
            "ara-reason-qwen3-1.7b-grpo-Q4_K_M.gguf".replace("reason", "rea\u017Fon")
        )
        val engine = OnDeviceLlamaEngine()
        for (filename in filenames) {
            assertTrue(ModelCatalog.isAraReasonGguf(filename))
            engine.setModelFile(File(filename))
            val action = engine.inferActionCommand("test", "", 64)
            val plan = engine.inferPlanOrActionJson("test", "", 64)
            assertTrue(action.exceptionOrNull()?.message.orEmpty().contains("Chat only"))
            assertTrue(plan.exceptionOrNull()?.message.orEmpty().contains("Chat only"))
        }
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
