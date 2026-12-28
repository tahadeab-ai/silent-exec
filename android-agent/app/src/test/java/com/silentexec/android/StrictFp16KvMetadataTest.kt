package com.silentexec.android

import com.silentexec.android.nlp.StrictFp16KvMetadata
import com.silentexec.android.nlp.readStrictFp16KvMetadata
import com.silentexec.android.nlp.GgufLoadContextPlan
import com.silentexec.android.nlp.selectGgufLoadContextPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream

class StrictFp16KvMetadataTest {
    private data class Entry(val key: String, val type: Int, val bytes: ByteArray)

    private fun le(value: Long, width: Int): ByteArray =
        ByteArray(width) { i -> (value ushr (i * 8)).toByte() }

    private fun text(value: String): ByteArray = value.toByteArray(Charsets.UTF_8).let {
        le(it.size.toLong(), 8) + it
    }

    private fun uint(key: String, value: Long): Entry = Entry(key, 4, le(value, 4))
    private fun string(key: String, value: String): Entry = Entry(key, 8, text(value))

    private fun explicit(arch: String = "llama") = listOf(
        string("general.architecture", arch),
        uint("$arch.block_count", 32),
        uint("$arch.attention.head_count", 32),
        uint("$arch.attention.head_count_kv", 8),
        uint("$arch.attention.key_length", 128),
        uint("$arch.attention.value_length", 128)
    )

    private fun header(entries: List<Entry>, declaredCount: Long = entries.size.toLong()): ByteArray =
        ByteArrayOutputStream().apply {
            write("GGUF".toByteArray(Charsets.US_ASCII))
            write(le(3, 4)); write(le(1, 8)); write(le(declaredCount, 8))
            for (entry in entries) {
                write(text(entry.key))
                write(le(entry.type.toLong(), 4))
                write(entry.bytes)
            }
        }.toByteArray()

    private fun parse(entries: List<Entry>) = readStrictFp16KvMetadata(ByteArrayInputStream(header(entries)))

    @Test fun completeDenseArchitectureUsesExplicitKAndVDimensions() {
        for (arch in listOf("llama", "qwen2", "qwen3")) {
            val metadata = requireNotNull(parse(explicit(arch)))
            assertEquals(StrictFp16KvMetadata(32, 8, 128, 128), metadata)
            assertEquals(512L, metadata.estimateMb(4096)) // 32*8*(128+128)*2*4096
            assertEquals(256L, metadata.estimateMb(2048))
        }
        assertEquals(1L, StrictFp16KvMetadata(1, 1, 1, 1).estimateMb(512))
        assertNull(StrictFp16KvMetadata(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE).estimateMb(262144))
        assertNull(StrictFp16KvMetadata(32, 8, 128, 64).estimateMb(4096))
    }

    @Test fun incompleteMetadataNeverFallsBackToLegacyGuesses() {
        val complete = explicit()
        for (index in complete.indices) {
            assertNull(parse(complete.filterIndexed { i, _ -> i != index }))
        }
        assertNull(parse(listOf(uint("llama.block_count", 32))))
    }

    @Test fun wrongArchitecturePrefixDuplicateAndAmbiguousMetadataDenyFallback() {
        val complete = explicit()
        assertNull(parse(complete.map { if (it.key == "llama.attention.value_length")
            uint("qwen2.attention.value_length", 128) else it }))
        // Duplicate/foreign values after the complete header fields are
        // still rejected; the parser cannot admit early.
        assertNull(parse(complete + uint("qwen2.attention.value_length", 128)))
        assertNull(parse(complete + uint("llama.block_count", 32)))
        assertNull(parse(complete + string("general.architecture", "llama")))
        assertNull(parse(complete + string("general.name", "x") + string("general.name", "x")))
        assertNull(parse(complete + uint("llama.attention.key_length_swa", 128)))
        assertNull(parse(complete + uint("llama.attention.sliding_window", 1024)))
        assertNull(parse(complete + uint("llama.ssm.state_size", 16)))
    }

    @Test fun unsupportedHybridOrInconsistentDimensionsDenyFallback() {
        for (arch in listOf("qwen35", "qwen35moe", "qwen3next", "llama4", "unknown", "qwen3moe")) {
            assertNull(parse(explicit(arch)))
        }
        val complete = explicit()
        assertNull(parse(complete.map { if (it.key == "llama.attention.value_length")
            uint(it.key, 64) else it }))
        assertNull(parse(complete.map { if (it.key == "llama.attention.head_count_kv")
            uint(it.key, 7) else it }))
        assertNull(parse(complete.map { if (it.key == "llama.attention.head_count_kv")
            Entry(it.key, 9, le(4, 4) + le(1, 8) + le(8, 4)) else it }))
        assertNull(parse(complete.map { if (it.key == "llama.block_count")
            uint(it.key, 0) else it }))
    }

    @Test fun completeScanRequiredAndHeaderBudgetBounded() {
        val complete = explicit()
        val trailing = complete + string("general.name", "truncated")
        val raw = header(trailing)
        assertNull(readStrictFp16KvMetadata(ByteArrayInputStream(raw.copyOf(raw.size - 1))))
        assertNull(readStrictFp16KvMetadata(ByteArrayInputStream(header(complete, 2049))))
        assertNull(readStrictFp16KvMetadata(ByteArrayInputStream(header(complete, complete.size.toLong() + 1))))
        val large = complete + Entry("tokenizer.some_array", 9,
            le(0, 4) + le(1_048_576, 8) + ByteArray(1_048_576))
        assertNull(parse(large))
        assertNull(parse(complete + Entry("unknown.nested", 9, le(9, 4) + le(1, 8))))
        val validWithArray = complete + Entry("unknown.array", 9, le(4, 4) + le(2, 8) + le(1, 4) + le(2, 4))
        assertEquals(StrictFp16KvMetadata(32, 8, 128, 128), parse(validWithArray))
        val input = ByteArrayInputStream(header(complete) + byteArrayOf(9, 8, 7))
        requireNotNull(readStrictFp16KvMetadata(input))
        assertEquals(3, input.available()) // tensor/descriptors beyond header not traversed
    }

    @Test fun scalarReadsUseExactBulkReadsEvenWithShortReadStream() {
        val source = ByteArrayInputStream(header(explicit()) + byteArrayOf(9, 8, 7))
        val shortReads = object : FilterInputStream(source) {
            override fun read(): Int = throw AssertionError("Unexpected per-byte stream read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(length, 2))
        }
        assertEquals(StrictFp16KvMetadata(32, 8, 128, 128), readStrictFp16KvMetadata(shortReads))
        assertEquals(3, source.available())
    }

    @Test fun onlyStrictMetadataAuthorizesSameBudgetFp16Plan() {
        val strict = requireNotNull(parse(explicit()))
        val estimateQ8: (Int) -> Long = { it.toLong() / 16 }
        // Existing heuristic may admit a primary quantized allocation. A
        // missing strict dimension must still yield no FP16 fallback.
        assertEquals(GgufLoadContextPlan(4096, 0),
            selectGgufLoadContextPlan(4096, 256, estimateQ8, null))
        assertEquals(GgufLoadContextPlan(4096, 2048),
            selectGgufLoadContextPlan(4096, 256, estimateQ8, { strict.estimateMb(it) ?: Long.MAX_VALUE }))
    }
}
