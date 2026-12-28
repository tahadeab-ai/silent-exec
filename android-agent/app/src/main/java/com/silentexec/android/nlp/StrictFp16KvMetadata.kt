package com.silentexec.android.nlp

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Fully explicit scalar KV dimensions for known dense-attention GGUF layouts.
 * Used only to admit FP16 retries, not as a total-memory guarantee.
 */
internal data class StrictFp16KvMetadata(
    val layers: Int,
    val kvHeads: Int,
    val keyDimension: Int,
    val valueDimension: Int
) {
    fun estimateMb(tokens: Int): Long? = runCatching {
        require(tokens in 512..262144 && layers > 0 && kvHeads > 0 &&
            keyDimension > 0 && keyDimension == valueDimension)
        val dimensions = Math.addExact(keyDimension.toLong(), valueDimension.toLong())
        val perLayer = Math.multiplyExact(kvHeads.toLong(), dimensions)
        val perToken = Math.multiplyExact(Math.multiplyExact(layers.toLong(), perLayer), 2L)
        val bytes = Math.multiplyExact(perToken, tokens.toLong())
        val mib = 1024L * 1024L
        bytes / mib + if (bytes % mib == 0L) 0L else 1L
    }.getOrNull()
}

// Pinned llama.cpp distinguishes these dense architecture names from
// llama4, qwen35/qwen3next, MoE/VL and other hybrid/unsupported layouts.
private val denseArchitectures = setOf("llama", "qwen2", "qwen3")
private val requiredSuffixes = listOf(
    ".block_count", ".attention.head_count", ".attention.head_count_kv",
    ".attention.key_length", ".attention.value_length"
)
private const val MAX_HEADER_BYTES = 1024 * 1024
private const val MAX_METADATA_KEYS = 2048
private const val MAX_KEY_BYTES = 4096
private const val MAX_STRING_BYTES = 1024 * 1024
private const val MAX_ARRAY_ELEMENTS = 2_000_000L

/** Conservative, bounded metadata-only reader. No tensor bytes are traversed;
 * a complete metadata scan within the budget is required to detect duplicates
 * and alternate layout keys. Unsupported or incomplete headers deny fallback.
 */
internal fun readStrictFp16KvMetadata(input: InputStream): StrictFp16KvMetadata? {
    return try {
        val h = BoundedGgufHeader(input)
        if (!h.bytes(4).contentEquals(byteArrayOf(71, 71, 85, 70))) return null
        require(h.u32() in 2L..3L)
        require(h.u64() > 0L) // tensor count; tensor descriptors/data are not read
        val kvCount = h.u64()
        require(kvCount in 1L..MAX_METADATA_KEYS.toLong())
        val seen = HashSet<String>()
        val values = HashMap<String, Int>()
        var architecture: String? = null
        repeat(kvCount.toInt()) {
            val key = h.string(MAX_KEY_BYTES)
            require(key.isNotEmpty() && seen.add(key))
            val type = h.u32()
            when {
                key == "general.architecture" -> {
                    require(type == 8L)
                    val name = h.string(128)
                    if (name !in denseArchitectures) return null
                    architecture = name
                }
                requiredSuffixes.any { key.endsWith(it) } -> {
                    require(type == 4L) // explicit UINT32, no per-layer arrays or guessed defaults
                    val value = h.u32()
                    require(value in 1L..Int.MAX_VALUE.toLong())
                    values[key] = value.toInt()
                }
                // Refuse alternate per-layer/SWA/MLA or recurrent layout hints,
                // rather than extrapolating a single full-attention dimension.
                key.contains(".attention.key_length_") ||
                    key.contains(".attention.value_length_") ||
                    key.contains(".attention.sliding_window") ||
                    key.contains(".ssm.") -> return null
                else -> h.skipValue(type)
            }
        }
        val arch = architecture ?: return null
        val required = requiredSuffixes.map { arch + it }.toSet()
        require(values.keys == required)
        val layers = values.getValue("$arch.block_count")
        val heads = values.getValue("$arch.attention.head_count")
        val kvHeads = values.getValue("$arch.attention.head_count_kv")
        val keyDim = values.getValue("$arch.attention.key_length")
        val valueDim = values.getValue("$arch.attention.value_length")
        require(layers in 1..256 && heads in 1..256 && kvHeads in 1..heads &&
            heads % kvHeads == 0 && keyDim in 1..1024 && keyDim == valueDim)
        StrictFp16KvMetadata(layers, kvHeads, keyDim, valueDim)
    } catch (_: Exception) {
        null
    }
}

private class BoundedGgufHeader(private val input: InputStream) {
    private var remaining = MAX_HEADER_BYTES
    private val scratch = ByteArray(8192)

    fun u32(): Long {
        readFully(scratch, 4)
        var result = 0L
        repeat(4) { result = result or ((scratch[it].toLong() and 0xffL) shl (8 * it)) }
        return result
    }

    fun u64(): Long {
        readFully(scratch, 8)
        var result = 0L
        repeat(8) { result = result or ((scratch[it].toLong() and 0xffL) shl (8 * it)) }
        require(result >= 0) // reject unsigned values beyond our signed bounds
        return result
    }

    private fun readFully(destination: ByteArray, size: Int) {
        require(size in 0..remaining && size <= destination.size)
        var offset = 0
        while (offset < size) {
            val read = input.read(destination, offset, size - offset)
            require(read > 0)
            remaining -= read
            offset += read
        }
    }

    fun bytes(size: Int): ByteArray {
        require(size in 0..remaining)
        return ByteArray(size).also { readFully(it, size) }
    }

    fun string(maxBytes: Int): String {
        val length = u64()
        require(length <= maxBytes)
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes(length.toInt()))).toString()
    }

    private fun skipBytes(size: Long) {
        require(size in 0L..remaining.toLong())
        var left = size.toInt()
        while (left > 0) {
            val chunk = minOf(left, scratch.size)
            readFully(scratch, chunk)
            left -= chunk
        }
    }

    private fun skipString() {
        val length = u64()
        require(length <= MAX_STRING_BYTES)
        skipBytes(length)
    }

    private fun scalarWidth(type: Long): Long = when (type) {
        0L, 1L, 7L -> 1L
        2L, 3L -> 2L
        4L, 5L, 6L -> 4L
        10L, 11L, 12L -> 8L
        else -> throw IllegalArgumentException("Unsupported GGUF scalar type")
    }

    fun skipValue(type: Long) {
        when (type) {
            8L -> skipString()
            9L -> {
                val elementType = u32()
                val count = u64()
                require(count <= MAX_ARRAY_ELEMENTS)
                if (elementType == 8L) {
                    require(count <= remaining / 8L)
                    repeat(count.toInt()) { skipString() }
                } else {
                    // No nested arrays. Skip fixed-size scalar arrays without
                    // allocation and read all bytes to detect truncation.
                    skipBytes(Math.multiplyExact(count, scalarWidth(elementType)))
                }
            }
            else -> skipBytes(scalarWidth(type))
        }
    }
}
