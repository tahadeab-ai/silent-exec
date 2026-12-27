package com.silentexec.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TEST-ONLY proof of selective decoding of the public Android 12 tombstone wire
 * schema. No Android service, file, device trace, network or production wiring.
 * AOSP android-12.0.0_r1 debuggerd/proto/tombstone.proto (Apache-2.0 repository).
 */
private object SyntheticNativeTraceMetadata {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_THREADS = 64
    private const val MAX_FRAMES = 32
    private const val MAX_STRING = 512
    private const val MAX_FIELDS = 65_536
    private const val MAX_NS = 2_000_000_000L

    enum class Library(val basename: String) {
        LLAMA("libllama_jni.so")
        // Add more only when the exact release manifest supplies their Build-ID/range.
    }

    data class LibraryIdentity(val buildId: String, val executableRelativePcRanges: List<LongRange>)
    data class Manifest(val versionCode: Int, val libraries: Map<Library, LibraryIdentity>)
    /**
     * These facts MUST be established independently by a future API31+ caller
     * before opening the trace. Installed version alone is not crash version.
     * The test-only gate deliberately cannot query Android or real user data.
     */
    data class ExitGate(
        val userOptedIn: Boolean,
        val apiLevel: Int,
        val nativeCrash: Boolean,
        val exactOwnMainProcess: Boolean,
        val verifiedCrashVersionCode: Int?,
        val expectedUid: Long,
        val expectedPid: Long
    )
    data class Frame(val ordinal: Int, val library: Library, val buildId: String, val relativePc: Long)
    data class Preview(val versionCode: Int, val signal: Int, val frames: List<Frame>)

    fun extract(
        gate: ExitGate,
        manifest: Manifest,
        openTrace: () -> InputStream?,
        byteCap: Int = MAX_BYTES
    ): Preview? {
        if (!gate.userOptedIn || gate.apiLevel < 31 || !gate.nativeCrash || !gate.exactOwnMainProcess ||
            gate.expectedUid <= 0 || gate.expectedPid !in 1..Int.MAX_VALUE.toLong() || gate.verifiedCrashVersionCode != manifest.versionCode ||
            byteCap !in 1..MAX_BYTES || manifest.versionCode <= 0 || manifest.libraries.isEmpty() ||
            manifest.libraries.values.any { identity ->
                !validBuildId(identity.buildId) || identity.executableRelativePcRanges.size !in 1..16 ||
                    identity.executableRelativePcRanges.any { it.isEmpty() || it.first < 0 }
            }) return null
        return try {
            openTrace()?.use { stream ->
                val reader = Wire(stream, byteCap)
                parseTombstone(reader, gate, manifest)
            }
        } catch (_: Exception) {
            // No parser exception text, raw bytes, path or partial frames are returned.
            null
        }
    }

    private fun parseTombstone(r: Wire, gate: ExitGate, manifest: Manifest): Preview? {
        var arch: Long? = null
        var pid: Long? = null
        var tid: Long? = null
        var uid: Long? = null
        var signal: Long? = null
        val threads = mutableMapOf<Long, List<Frame>>()
        while (true) {
            val f = r.next(null) ?: break
            when (f.number) {
                1 -> { check(arch == null); arch = r.scalar(f, null) }
                5 -> { check(pid == null); pid = r.scalar(f, null) }
                6 -> { check(tid == null); tid = r.scalar(f, null) }
                7 -> { check(uid == null); uid = r.scalar(f, null) }
                10 -> { check(signal == null); signal = readSignal(r, r.enter(f, null)) }
                16 -> {
                    check(threads.size < MAX_THREADS)
                    val entry = threadEntry(r, r.enter(f, null), manifest)
                    check(threads.put(entry.first, entry.second) == null)
                }
                else -> r.skip(f, null)
            }
        }
        val crashSignal = signal ?: return null
        if (arch != 1L || uid != gate.expectedUid || pid != gate.expectedPid || tid == null || tid <= 0 ||
            crashSignal !in setOf(4L, 6L, 7L, 8L, 11L)) return null
        val frames = threads[tid].orEmpty()
        if (frames.isEmpty()) return null
        return Preview(manifest.versionCode, crashSignal.toInt(), frames)
    }

    private fun readSignal(r: Wire, end: Int): Long {
        var value: Long? = null
        while (true) {
            val f = r.next(end) ?: break
            if (f.number == 1) { check(value == null); value = r.scalar(f, end) }
            else r.skip(f, end)
        }
        return checkNotNull(value)
    }

    private fun threadEntry(r: Wire, end: Int, manifest: Manifest): Pair<Long, List<Frame>> {
        var key: Long? = null
        var thread: Pair<Long, List<Frame>>? = null
        while (true) {
            val f = r.next(end) ?: break
            when (f.number) {
                1 -> { check(key == null); key = r.scalar(f, end) }
                2 -> { check(thread == null); thread = readThread(r, r.enter(f, end), manifest) }
                else -> r.skip(f, end)
            }
        }
        val id = checkNotNull(key)
        val parsed = checkNotNull(thread)
        check(id in 1..Int.MAX_VALUE.toLong() && id == parsed.first)
        return parsed
    }

    private fun readThread(r: Wire, end: Int, manifest: Manifest): Pair<Long, List<Frame>> {
        var id: Long? = null
        var ordinal = 0
        val frames = mutableListOf<Frame>()
        while (true) {
            val f = r.next(end) ?: break
            when (f.number) {
                1 -> { check(id == null); id = r.scalar(f, end) }
                4 -> {
                    check(ordinal < MAX_FRAMES)
                    frame(r, r.enter(f, end), manifest, ordinal)?.let(frames::add)
                    ordinal++
                }
                else -> r.skip(f, end)
            }
        }
        return checkNotNull(id) to frames
    }

    private fun frame(r: Wire, end: Int, manifest: Manifest, ordinal: Int): Frame? {
        var pc: Long? = null
        var library: Library? = null
        var sawFile = false
        var build: String? = null
        while (true) {
            val f = r.next(end) ?: break
            when (f.number) {
                1 -> { check(pc == null); pc = r.scalar(f, end) }
                6 -> {
                    check(!sawFile); sawFile = true
                    // Only transient in-memory classification, never retained in Preview.
                    library = identify(r.ascii(f, end))
                }
                8 -> {
                    check(build == null)
                    build = r.ascii(f, end).lowercase()
                }
                else -> r.skip(f, end)
            }
        }
        val lib = library ?: return null
        val expected = manifest.libraries[lib] ?: return null
        val rel = pc ?: return null
        if (build == null || !validBuildId(build) || build != expected.buildId.lowercase() ||
            expected.executableRelativePcRanges.none { rel in it }) return null
        return Frame(ordinal, lib, build, rel)
    }

    private fun identify(path: String): Library? = Library.entries.firstOrNull { lib ->
        // Android app packaged/installed ARM64 native libraries only. No system,
        // anonymous, arbitrary directories, or suffix-only lookalikes.
        path == lib.basename ||
            (path.startsWith("/data/app/") &&
                (path.endsWith("/base.apk!lib/arm64-v8a/${lib.basename}") ||
                    path.endsWith("/base.apk!/lib/arm64-v8a/${lib.basename}") ||
                    path.endsWith("/lib/arm64/${lib.basename}")))
    }

    private fun validBuildId(id: String): Boolean = id.length in 8..128 && id.length % 2 == 0 &&
        id.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private data class Field(val number: Int, val wire: Int)
    /**
     * Tiny selective reader, not a general protobuf implementation. Only
     * fixed-depth known messages are entered; unknown fields are skipped.
     * No unknown-field retention, raw message object, or payload persistence.
     * Caller must also close/cancel a blocked InputStream on its bounded worker.
     */
    private class Wire(private val input: InputStream, private val cap: Int) {
        private var pos = 0
        private var fieldCount = 0
        private val started = System.nanoTime()

        private fun guard(end: Int?) {
            check(System.nanoTime() - started <= MAX_NS)
            check(pos < cap && (end == null || pos < end))
        }
        private fun byte(end: Int?, eofAllowed: Boolean = false): Int {
            guard(end)
            val b = input.read()
            if (b == -1) { check(eofAllowed); return -1 }
            pos++
            return b
        }
        private fun varint(end: Int?, first: Int? = null): Long {
            var value = 0L
            repeat(10) { i ->
                val b = if (i == 0 && first != null) first else byte(end)
                check(i < 9 || b <= 1)
                value = value or ((b and 127).toLong() shl (i * 7))
                if ((b and 128) == 0) {
                    check(i == 0 || b != 0) // conservative canonical encoding
                    return value
                }
            }
            error("invalid wire")
        }
        fun next(end: Int?): Field? {
            if (end != null && pos == end) return null
            val b = byte(end, end == null)
            if (b == -1) return null
            check(++fieldCount <= MAX_FIELDS)
            val tag = varint(end, b)
            val number = tag ushr 3
            val wire = (tag and 7).toInt()
            check(number in 1..536870911L && wire in setOf(0, 1, 2, 5))
            return Field(number.toInt(), wire)
        }
        fun scalar(f: Field, end: Int?): Long {
            check(f.wire == 0)
            return varint(end)
        }
        fun enter(f: Field, end: Int?): Int {
            check(f.wire == 2)
            val size = varint(end)
            val ceiling = minOf(cap, end ?: cap)
            check(size in 0..(ceiling - pos).toLong())
            return pos + size.toInt()
        }
        fun ascii(f: Field, end: Int?): String {
            val stop = enter(f, end)
            check(stop - pos <= MAX_STRING)
            val buf = ByteArray(stop - pos)
            try {
                for (i in buf.indices) {
                    val b = byte(stop)
                    check(b in 32..126)
                    buf[i] = b.toByte()
                }
                return buf.toString(Charsets.US_ASCII)
            } finally { buf.fill(0) }
        }
        private fun discard(stop: Int) {
            // InputStream.skip can move beyond EOF without proving skipped
            // bytes existed. Read and immediately zero a bounded scratch buffer.
            val scratch = ByteArray(minOf(4096, stop - pos))
            try {
                while (pos < stop) {
                    guard(stop)
                    val requested = minOf(scratch.size, stop - pos)
                    val n = input.read(scratch, 0, requested)
                    check(n in 0..requested)
                    if (n == 0) byte(stop) else pos += n
                    scratch.fill(0)
                }
            } finally { scratch.fill(0) }
        }
        fun skip(f: Field, end: Int?) {
            when (f.wire) {
                0 -> varint(end)
                1 -> discardFixed(8, end)
                2 -> discard(enter(f, end))
                5 -> discardFixed(4, end)
                else -> error("invalid wire")
            }
        }
        private fun discardFixed(size: Int, end: Int?) {
            check(size <= minOf(cap, end ?: cap) - pos)
            discard(pos + size)
        }
    }
}

class NativeTombstoneMetadataSyntheticTest {
    private val buildId = "0123456789abcdef0123456789abcdef"
    private val gate = SyntheticNativeTraceMetadata.ExitGate(
        userOptedIn = true, apiLevel = 31, nativeCrash = true, exactOwnMainProcess = true,
        verifiedCrashVersionCode = 36, expectedUid = 10123, expectedPid = 321
    )
    private val manifest = SyntheticNativeTraceMetadata.Manifest(36, mapOf(
        SyntheticNativeTraceMetadata.Library.LLAMA to SyntheticNativeTraceMetadata.LibraryIdentity(buildId, listOf(1L..0x100000L))
    ))

    @Test
    fun extractsOnlyCrashingThreadAndAllowlistedExactBuildRelativePcAndSignal() {
        val data = tombstone(
            threadEntry(88, frame(0x89, "libllama_jni.so", buildId)),
            threadEntry(77,
                frame(0x1234, "/data/app/example/base.apk!/lib/arm64-v8a/libllama_jni.so", buildId.uppercase()),
                frame(0x22, "/data/app/example/lib/arm64/lib-other.so", buildId),
                frame(0x33, "/data/app/example/lib/arm64/libllama_jni.so", "fedcba9876543210"))
        )
        val result = checkNotNull(parse(data))
        assertEquals(36, result.versionCode)
        assertEquals(11, result.signal)
        assertEquals(listOf(SyntheticNativeTraceMetadata.Frame(
            0, SyntheticNativeTraceMetadata.Library.LLAMA, buildId, 0x1234
        )), result.frames)
        val preview = result.toString()
        for (secret in listOf("PRIVATE_SYNTHETIC", "/data/app", "lib-other.so", "fedcba9876543210")) {
            assertFalse(preview.contains(secret))
        }
    }

    @Test
    fun consentIdentityVersionAndApiAreCheckedBeforeStreamIsOpened() {
        val invalid = listOf(gate.copy(userOptedIn = false), gate.copy(apiLevel = 30),
            gate.copy(nativeCrash = false), gate.copy(exactOwnMainProcess = false),
            gate.copy(verifiedCrashVersionCode = null), gate.copy(verifiedCrashVersionCode = 35),
            gate.copy(expectedPid = 0), gate.copy(expectedUid = 0))
        for (g in invalid) {
            var opened = false
            assertNull(SyntheticNativeTraceMetadata.extract(g, manifest, { opened = true; null }))
            assertFalse("Invalid gate must never open trace stream", opened)
        }
    }

    @Test
    fun unknownMismatchTruncatedOversizeAndDuplicateFailClosed() {
        val good = tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)))
        assertNull(parse(good.copyOf(good.size - 1)))
        assertNull(parse(good, cap = good.size - 1))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)), uid = 10124)))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)), pid = 322)))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)), arch = 3)))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)), signal = 15)))
        assertNull(parse(good + v(5, 321))) // duplicate PID
        assertNull(parse(tombstone(threadEntry(77, frame(10, "/tmp/libllama_jni.so", buildId)))))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", "fedcba9876543210")))))
        assertNull(parse(tombstone(threadEntry(77, frame(0x100001, "libllama_jni.so", buildId)))))
        assertNull(parse(tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)),
            threadEntry(77, frame(12, "libllama_jni.so", buildId)))))
        assertNull(parse(tombstone(threadEntry(77, *Array(33) { frame(10, "libllama_jni.so", buildId) }))))
        assertNull(parse(good + byteArrayOf(0x0e))) // invalid wire type
        assertNull(SyntheticNativeTraceMetadata.extract(gate, manifest, { null }))
    }

    @Test
    fun streamClosedOnSuccessAndMalformedInput() {
        val good = tombstone(threadEntry(77, frame(10, "libllama_jni.so", buildId)))
        for (data in listOf(good, good.copyOf(good.size - 1))) {
            var closed = false
            val input = object : ByteArrayInputStream(data) {
                override fun close() { closed = true; super.close() }
            }
            SyntheticNativeTraceMetadata.extract(gate, manifest, { input })
            assertTrue(closed)
        }
    }

    private fun parse(data: ByteArray, cap: Int = 4 * 1024 * 1024) =
        SyntheticNativeTraceMetadata.extract(gate, manifest, { ByteArrayInputStream(data) }, cap)
    // Deliberately place crash pid/tid/uid AFTER threads to verify arbitrary protobuf field order.
    private fun tombstone(vararg threads: ByteArray, uid: Long = 10123, pid: Long = 321,
                          arch: Long = 1, signal: Long = 11): ByteArray =
        v(1, arch) + threads.fold(byteArrayOf()) { acc, entry -> acc + bytes(16, entry) } +
            v(5, pid) + v(6, 77) + v(7, uid) + bytes(10, v(1, signal) + v(9, 0x12345678)) +
            bytes(14, "PRIVATE_SYNTHETIC".toByteArray()) +
            bytes(17, bytes(7, "PRIVATE_SYNTHETIC".toByteArray()))
    private fun threadEntry(id: Long, vararg frames: ByteArray): ByteArray =
        v(1, id) + bytes(2, v(1, id) + frames.fold(byteArrayOf()) { acc, frame -> acc + bytes(4, frame) } +
            bytes(5, bytes(4, "PRIVATE_SYNTHETIC".toByteArray())))
    private fun frame(rel: Long, path: String, id: String): ByteArray =
        v(1, rel) + v(2, 0x12345678) + bytes(6, path.toByteArray()) + bytes(8, id.toByteArray()) +
            bytes(4, "PRIVATE_SYNTHETIC".toByteArray())
    private fun v(field: Int, value: Long) = varint((field shl 3).toLong()) + varint(value)
    private fun bytes(field: Int, value: ByteArray) = varint(((field shl 3) or 2).toLong()) +
        varint(value.size.toLong()) + value
    private fun varint(value: Long): ByteArray = ByteArrayOutputStream().use { out ->
        var n = value
        while (n > 127) { out.write(((n and 127).toInt() or 128)); n = n ushr 7 }
        out.write(n.toInt())
        out.toByteArray()
    }
}
