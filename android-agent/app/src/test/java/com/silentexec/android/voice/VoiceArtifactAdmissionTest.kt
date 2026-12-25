package com.silentexec.android.voice

import com.silentexec.android.nlp.ProcessRuntimeOwnership
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class VoiceArtifactAdmissionTest {
    @get:Rule val temp = TemporaryFolder()

    private val modelBytes = byteArrayOf(1, 3, 5, 7, 9)
    private val vadBytes = byteArrayOf(2, 4, 6)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val model = PinnedVoiceArtifact(
        VoiceAssetKind.WHISPER_SMALL, "fixture/model", "a".repeat(40),
        "fixture-small.bin", modelBytes.size.toLong(), sha(modelBytes)
    )
    private val vad = PinnedVoiceArtifact(
        VoiceAssetKind.SILERO_VAD, "fixture/vad", "b".repeat(40),
        "fixture-vad.bin", vadBytes.size.toLong(), sha(vadBytes)
    )

    private fun installPair(root: File): File {
        val folder = File(root, VoiceArtifactAdmission.DIRECTORY)
        check(folder.mkdir())
        File(folder, model.filename).writeBytes(modelBytes)
        File(folder, vad.filename).writeBytes(vadBytes)
        return folder
    }

    @Test fun realCatalogPinsBothVoiceOnlyArtifactsAndExactBytes() {
        val small = WhisperVoiceArtifacts.model
        val detector = WhisperVoiceArtifacts.vad
        assertEquals("ggml-small-q5_1.bin", small.filename)
        assertEquals(190085487L, small.exactBytes)
        assertEquals("ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", small.sha256)
        assertEquals("https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/ggml-small-q5_1.bin", small.downloadUrl)
        assertEquals("ggml-silero-v5.1.2.bin", detector.filename)
        assertEquals(885098L, detector.exactBytes)
        assertEquals("29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf", detector.sha256)
        assertEquals("https://huggingface.co/ggml-org/whisper-vad/resolve/9ffd54a1e1ee413ddf265af9913beaf518d1639b/ggml-silero-v5.1.2.bin", detector.downloadUrl)
        assertEquals("MIT", small.license)
        assertEquals("MIT", detector.license)
        assertEquals(190970585L, WhisperVoiceArtifacts.totalBytes)
    }

    @Test fun optInIsExplicitEvenForCompletePairAndNoFilesAreCreated() {
        val admission = VoiceArtifactAdmission(model, vad)
        val root = temp.newFolder("private")
        val nonexistent = File(root, "does-not-exist")
        assertEquals(VoiceArtifactStatus.NotOptedIn, admission.inspect(nonexistent))
        assertFalse(nonexistent.exists())
        assertEquals(VoiceArtifactStatus.Missing(vad.kind), admission.inspect(root, true))
        assertFalse(File(root, VoiceArtifactAdmission.DIRECTORY).exists())
        installPair(root)
        assertEquals(VoiceArtifactStatus.NotOptedIn, admission.inspect(root))
        assertEquals(VoiceArtifactStatus.VerifiedOnDisk, admission.inspect(root, true))
    }

    @Test fun missingCompanionAndPartFileAreNeverAdmitted() {
        val admission = VoiceArtifactAdmission(model, vad)
        val root = temp.newFolder("private")
        val folder = installPair(root)
        assertTrue(File(folder, model.filename).delete())
        File(folder, model.filename + ".part").writeBytes(modelBytes)
        assertEquals(VoiceArtifactStatus.Missing(model.kind), admission.inspect(root, true))
        assertTrue(File(folder, vad.filename).delete())
        assertEquals(VoiceArtifactStatus.Missing(vad.kind), admission.inspect(root, true))
    }

    @Test fun tooShortTooLongAndSameSizeTamperingFailAndRecheckDoesNotCacheTrust() {
        val admission = VoiceArtifactAdmission(model, vad)
        val root = temp.newFolder("private")
        val folder = installPair(root)
        assertEquals(VoiceArtifactStatus.VerifiedOnDisk, admission.inspect(root, true))
        val modelFile = File(folder, model.filename)
        modelFile.writeBytes(byteArrayOf(1))
        assertEquals(VoiceArtifactStatus.WrongSize(model.kind), admission.inspect(root, true))
        modelFile.writeBytes(modelBytes + byteArrayOf(0))
        assertEquals(VoiceArtifactStatus.WrongSize(model.kind), admission.inspect(root, true))
        modelFile.writeBytes(modelBytes.copyOf().apply { this[0] = 0 })
        assertEquals(VoiceArtifactStatus.WrongDigest(model.kind), admission.inspect(root, true))
        modelFile.writeBytes(modelBytes)
        val vadFile = File(folder, vad.filename)
        vadFile.writeBytes(vadBytes.copyOf().apply { this[0] = 0 })
        assertEquals(VoiceArtifactStatus.WrongDigest(vad.kind), admission.inspect(root, true))
        vadFile.writeBytes(vadBytes)
        assertEquals(VoiceArtifactStatus.VerifiedOnDisk, admission.inspect(root, true))
    }

    @Test fun symlinkToMatchingArtifactOutsideOrInsidePrivateDirectoryIsRejected() {
        val admission = VoiceArtifactAdmission(model, vad)
        val root = temp.newFolder("private")
        val folder = installPair(root)
        val outside = File(temp.newFolder("outside"), model.filename).apply { writeBytes(modelBytes) }
        val target = File(folder, model.filename)
        assertTrue(target.delete())
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        assertEquals(VoiceArtifactStatus.InvalidPath, admission.inspect(root, true))
        assertTrue(target.delete())
        val inside = File(folder, "alternate.bin").apply { writeBytes(modelBytes) }
        Files.createSymbolicLink(target.toPath(), inside.toPath())
        assertEquals(VoiceArtifactStatus.InvalidPath, admission.inspect(root, true))
        assertArrayEquals(modelBytes, outside.readBytes())
        assertArrayEquals(modelBytes, inside.readBytes())
    }

    @Test fun symlinkedVoiceDirectoryAndDirectoryAtArtifactPathAreRejected() {
        val admission = VoiceArtifactAdmission(model, vad)
        val root = temp.newFolder("private")
        val outside = installPair(temp.newFolder("outside"))
        val folder = File(root, VoiceArtifactAdmission.DIRECTORY)
        Files.createSymbolicLink(folder.toPath(), outside.toPath())
        assertEquals(VoiceArtifactStatus.InvalidPath, admission.inspect(root, true))
        assertTrue(folder.delete())
        installPair(root)
        val target = File(folder, model.filename)
        assertTrue(target.delete())
        assertTrue(target.mkdir())
        assertEquals(VoiceArtifactStatus.InvalidPath, admission.inspect(root, true))
    }

    @Test fun artifactDescriptorDoesNotPermitTraversalMutableRefOrOtherLicense() {
        for (change in listOf<() -> PinnedVoiceArtifact>(
            { model.copy(filename = "../fixture.bin") },
            { model.copy(filename = "/fixture.bin") },
            { model.copy(filename = "fixture..bin") },
            { model.copy(repo = "../model") },
            { model.copy(revision = "main") },
            { model.copy(license = "GPL-3.0") },
            { model.copy(sha256 = "123") },
            { model.copy(exactBytes = 0) },
            { model.copy(exactBytes = Long.MAX_VALUE) }
        )) {
            try { change(); fail("Invalid pin was accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    /**
     * Documents the current gate's deliberate SHARED worker semantics, not
     * Whisper readiness. A future exclusive runtime API must keep ordinary
     * work distinct and prove release of resident llama/LiteRT before voice.
     */
    @Test fun ordinaryRuntimeWorkLeaseCannotBeUsedAsExclusiveVoicePermit() {
        val gate = ProcessRuntimeOwnership()
        val owner = checkNotNull(gate.tryAcquire())
        val first = checkNotNull(gate.tryStartWork(owner))
        val second = checkNotNull(gate.tryStartWork(owner))
        assertNull(gate.tryAcquire()) // distinct process owner is excluded
        var cleanup = 0
        assertTrue(gate.beginRetirement(owner) { cleanup++ })
        assertNull(gate.tryStartWork(owner))
        first.close()
        assertEquals(0, cleanup) // second SAME-owner worker still outstanding
        second.close()
        assertEquals(1, cleanup)
        assertTrue(gate.finishRetirement(owner, cleanupSucceeded = true))
        assertNotNull(gate.tryAcquire())
    }
}
