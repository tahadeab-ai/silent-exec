package com.silentexec.android.core

import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.nlp.ModelRuntimeType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

enum class RamTier(val labelEn: String, val labelAr: String) {
    ULTRA_LIGHT("Ultra-Light (<1 GB)", "خفيف جداً (<1 GB)"),
    RECOMMENDED("Recommended (4–6 GB RAM)", "موصى به (4–6 GB RAM)"),
    PRO("Pro (8 GB+ RAM)", "احترافي (8 GB+ RAM)")
}

data class CatalogModelEntry(
    val id: String,
    val displayName: String,
    val repoId: String,
    val filename: String,
    val downloadUrl: String,
    /** Exact for entries with a pinned digest; advisory for other entries. */
    val sizeBytes: Long,
    val contextLength: Int,
    val ramTier: RamTier,
    val badges: List<String>,
    val description: String,
    val isDefaultRecommended: Boolean = false,
    val runtimeType: ModelRuntimeType = ModelRuntimeType.LLAMA_CPP,
    val expectedSha256: String? = null
) {
    fun toModelReleaseItem(): ModelReleaseItem = ModelReleaseItem(
        tag = "curated-edge",
        filename = filename,
        sizeBytes = sizeBytes,
        downloadUrl = downloadUrl,
        checksumsUrl = null,
        description = description,
        expectedSha256 = expectedSha256
    )
}

data class HfRepoSummary(
    val repoId: String,
    val downloads: Int,
    val likes: Int
)

object ModelCatalog {

    const val ARA_REASON_ID = "ara-reason-qwen3-1.7b-grpo"
    const val ARA_REASON_FILENAME = "Qwen3-1.7B.Q4_K_M.gguf"
    const val ARA_REASON_CHAT_PROMPT =
        "أنت مساعد ذكي متخصص في حل المسائل الرياضية. فكّر خطوة بخطوة باللغة العربية الفصحى الواضحة داخل الوسمين <think>...</think>، ثم اكتب الإجابة الرقمية النهائية فقط داخل الوسمين <answer>...</answer> دون أي نص إضافي بعدهما."

    fun isAraReasonGguf(filename: String): Boolean {
        val name = filename.trim()
        if (!name.endsWith(".gguf", ignoreCase = true)) return false
        return name.startsWith("$ARA_REASON_ID-", ignoreCase = true) ||
            name.equals("Qwen3-1.7B.Q4_K_M.gguf", ignoreCase = true) ||
            name.equals("Qwen3-1.7B.Q8_0.gguf", ignoreCase = true)
    }

    private val json = Json { ignoreUnknownKeys = true }

    val ENTRIES: List<CatalogModelEntry> = listOf(
        CatalogModelEntry(
            id = "qwen3.5-2b",
            displayName = "Qwen3.5-2B-Q4_K_M",
            repoId = "unsloth/Qwen3.5-2B-GGUF",
            filename = "Qwen3.5-2B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
            sizeBytes = 1_280_835_840L, // ~1.19 GiB / 1.28 GB (advisory)
            contextLength = 262_144,
            ramTier = RamTier.RECOMMENDED,
            badges = listOf("Arabic ✓", "Agent/JSON ★", "256K Context", "Non-Thinking"),
            description = "unsloth/Qwen3.5-2B • Recommended Default for Agent & Arabic • Non-thinking by default",
            isDefaultRecommended = true
        ),
        CatalogModelEntry(
            id = ARA_REASON_ID,
            displayName = "Ara-Reason Qwen3-1.7B GRPO v2.0.0 (Arabic Math)",
            repoId = "tahadhiab/$ARA_REASON_ID",
            filename = ARA_REASON_FILENAME,
            downloadUrl = "https://huggingface.co/tahadhiab/$ARA_REASON_ID/resolve/d95530ffc39697bee809b565cfe11ee05702d342/$ARA_REASON_FILENAME",
            sizeBytes = 1_107_415_360L,
            // Git LFS SHA-256 at tag v2.0.0 (commit d95530ffc39697bee809b565cfe11ee05702d342).
            expectedSha256 = "36f871c22bee5e7ad8d5bf9ef2baae8c3ad8414166a5b9f4db41faf77cb6cd89",
            contextLength = 40_960,
            ramTier = RamTier.RECOMMENDED,
            badges = listOf("Arabic Math", "Chat Only", "Q4_K_M", "Apache-2.0"),
            description = "tahadhiab/Ara-Reason v2.0.0 • Offline Arabic mathematical reasoning in Chat; not for Agent"
        ),
        CatalogModelEntry(
            id = "lfm2.5-2.6b",
            displayName = "LFM2.5-2.6B-Q4_K_M",
            repoId = "LiquidAI/LFM2.5-2.6B-GGUF",
            filename = "LFM2.5-2.6B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/LiquidAI/LFM2.5-2.6B-GGUF/resolve/main/LFM2.5-2.6B-Q4_K_M.gguf",
            sizeBytes = 1_793_148_518L, // 1.67 GB
            contextLength = 131_072,
            ramTier = RamTier.RECOMMENDED,
            badges = listOf("Agent/JSON ★", "128K Context", "Non-Thinking"),
            description = "LiquidAI/LFM2.5-2.6B • Non-thinking Agentic RL model"
        ),
        CatalogModelEntry(
            id = "lfm3-1.7b",
            displayName = "LFM3-1.7B-Q4_K_M",
            repoId = "LiquidAI/LFM3-1.7B-GGUF",
            filename = "LFM3-1.7B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf",
            sizeBytes = 1_181_116_006L, // ~1.10 GiB (advisory)
            contextLength = 262_144,
            ramTier = RamTier.RECOMMENDED,
            badges = listOf("Arabic ✓", "256K Context", "Thinking"),
            description = "LiquidAI/LFM3-1.7B • Fast edge model with Arabic & Thinking support"
        ),
        CatalogModelEntry(
            id = "qwen3.5-0.8b",
            displayName = "Qwen3.5-0.8B-Q4_K_M",
            repoId = "unsloth/Qwen3.5-0.8B-GGUF",
            filename = "Qwen3.5-0.8B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
            sizeBytes = 569_083_166L, // 0.53 GB
            contextLength = 262_144,
            ramTier = RamTier.ULTRA_LIGHT,
            badges = listOf("Arabic ✓", "256K Context", "Ultra-Fast"),
            description = "unsloth/Qwen3.5-0.8B • Ultra-fast low-RAM edge model"
        ),
        CatalogModelEntry(
            id = "gemma-3-1b-it",
            displayName = "Gemma-3-1B-IT-Q4_K_M",
            repoId = "unsloth/gemma-3-1b-it-GGUF",
            filename = "gemma-3-1b-it-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q4_K_M.gguf",
            sizeBytes = 869_730_877L, // 0.81 GB
            contextLength = 32_768,
            ramTier = RamTier.ULTRA_LIGHT,
            badges = listOf("32K Context", "Non-Thinking"),
            description = "unsloth/gemma-3-1b-it • Fast general chat for low-RAM devices"
        ),
        CatalogModelEntry(
            id = "qwen3-4b-instruct-2507",
            displayName = "Qwen3-4B-Instruct-2507-Q4_K_M",
            repoId = "unsloth/Qwen3-4B-Instruct-2507-GGUF",
            filename = "Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
            sizeBytes = 2_684_354_560L, // 2.50 GB
            contextLength = 262_144,
            ramTier = RamTier.PRO,
            badges = listOf("Arabic ✓", "Agent/JSON ★", "256K Context", "Non-Thinking"),
            description = "unsloth/Qwen3-4B-Instruct-2507 • Non-thinking 4B powerhouse (8GB RAM)"
        ),
        CatalogModelEntry(
            id = "qwen3.5-4b",
            displayName = "Qwen3.5-4B-Q4_K_M",
            repoId = "unsloth/Qwen3.5-4B-GGUF",
            filename = "Qwen3.5-4B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
            sizeBytes = 2_942_052_598L, // 2.74 GB
            contextLength = 262_144,
            ramTier = RamTier.PRO,
            badges = listOf("Arabic ✓", "Agent/JSON ★", "256K Context"),
            description = "unsloth/Qwen3.5-4B • Pro 4B flagship mobile model (8GB+ RAM)"
        ),
        CatalogModelEntry(
            id = "phi-4-mini-instruct",
            displayName = "Phi-4-Mini-Instruct-Q4_K_M",
            repoId = "bartowski/microsoft_Phi-4-mini-instruct-GGUF",
            filename = "microsoft_Phi-4-mini-instruct-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/microsoft_Phi-4-mini-instruct-GGUF/resolve/main/microsoft_Phi-4-mini-instruct-Q4_K_M.gguf",
            sizeBytes = 2_673_617_141L, // 2.49 GB
            contextLength = 131_072,
            ramTier = RamTier.PRO,
            badges = listOf("Arabic ✓", "Coding", "128K Context"),
            description = "bartowski/microsoft_Phi-4-mini-instruct • Strong Arabic & Coding"
        ),
        CatalogModelEntry(
            id = "gemma-4-e2b-it",
            displayName = "Gemma-4-E2B-IT-Q4_K_M",
            repoId = "unsloth/gemma-4-E2B-it-GGUF",
            filename = "gemma-4-E2B-it-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf",
            sizeBytes = 3_339_337_072L, // 3.11 GB
            contextLength = 131_072,
            ramTier = RamTier.PRO,
            badges = listOf("GGUF (llama.cpp)", "Vision", "128K Context", "2026 Edge"),
            description = "unsloth/gemma-4-E2B-it • Google 2026 Edge model (6–8GB RAM)"
        ),
        CatalogModelEntry(
            id = "gemma3-1b-it-litertlm",
            displayName = "Gemma3-1B-IT (LiteRT-LM)",
            repoId = "litert-community/Gemma3-1B-IT",
            filename = "Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm",
            sizeBytes = 584_417_280L, // 557 MB
            contextLength = 4096,
            ramTier = RamTier.ULTRA_LIGHT,
            badges = listOf("LiteRT-LM", "CPU/GPU", "4K Context"),
            description = "litert-community/Gemma3-1B-IT • Official Google AI Edge .litertlm bundle",
            runtimeType = ModelRuntimeType.LITERT_LM
        ),
        CatalogModelEntry(
            id = "qwen2.5-1.5b-litertlm",
            displayName = "Qwen2.5-1.5B-Instruct (LiteRT-LM)",
            repoId = "litert-community/Qwen2.5-1.5B-Instruct",
            filename = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            sizeBytes = 1_597_922_856L, // 1.49 GB
            contextLength = 4096,
            ramTier = RamTier.RECOMMENDED,
            badges = listOf("LiteRT-LM", "Arabic ✓", "4K Context"),
            description = "litert-community/Qwen2.5-1.5B-Instruct • High-speed LiteRT-LM Q8 bundle",
            runtimeType = ModelRuntimeType.LITERT_LM
        )
    )

    fun findByFilename(filename: String): CatalogModelEntry? =
        ENTRIES.firstOrNull { it.filename.equals(filename.trim(), ignoreCase = true) }

    fun searchHuggingFaceRepos(query: String, limit: Int = 15): Result<List<HfRepoSummary>> = runCatching {
        val clean = query.trim()
        require(clean.isNotEmpty()) { "Search query cannot be empty" }
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val endpoint = "https://huggingface.co/api/models?search=$encoded&filter=gguf&sort=downloads&direction=-1&limit=$limit"
        val body = httpGet(endpoint)
        parseHuggingFaceSearchJson(body)
    }

    fun parseHuggingFaceSearchJson(jsonText: String): List<HfRepoSummary> {
        val arr = json.parseToJsonElement(jsonText).jsonArray
        return arr.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val downloads = obj["downloads"]?.jsonPrimitive?.intOrNull ?: 0
            val likes = obj["likes"]?.jsonPrimitive?.intOrNull ?: 0
            HfRepoSummary(repoId = id, downloads = downloads, likes = likes)
        }
    }

    fun listHuggingFaceGgufFiles(repoId: String): Result<List<ModelReleaseItem>> = runCatching {
        val endpoint = "https://huggingface.co/api/models/${repoId.trim()}/tree/main"
        val body = httpGet(endpoint)
        parseHuggingFaceGgufTree(repoId.trim(), body)
    }

    fun parseHuggingFaceGgufTree(repoId: String, jsonText: String): List<ModelReleaseItem> {
        val root = json.parseToJsonElement(jsonText).jsonArray
        val items = mutableListOf<ModelReleaseItem>()
        for (el in root) {
            val obj = el.jsonObject
            val type = obj["type"]?.jsonPrimitive?.content ?: continue
            if (type != "file") continue
            val path = obj["path"]?.jsonPrimitive?.content ?: continue
            if (!path.endsWith(".gguf", ignoreCase = true)) continue
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val filename = path.substringAfterLast('/')
            items.add(
                ModelReleaseItem(
                    tag = "hf-search",
                    filename = filename,
                    sizeBytes = size,
                    downloadUrl = "https://huggingface.co/$repoId/resolve/main/$path?download=true",
                    checksumsUrl = null,
                    description = repoId
                )
            )
        }
        return items.sortedBy { it.sizeBytes }
    }

    private fun httpGet(endpoint: String): String {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 10_000
        conn.readTimeout = 12_000
        conn.setRequestProperty("User-Agent", "SilentExec-Android")
        conn.setRequestProperty("Accept", "application/json")
        val code = conn.responseCode
        if (code !in 200..299) {
            throw IllegalStateException("Hugging Face API returned HTTP $code")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}
