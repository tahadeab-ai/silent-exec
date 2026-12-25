package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Actual Android API 34 filesystem compatibility with a tiny synthetic
 * private pair. No production asset directory, model, native context,
 * microphone, or network access. Not a power-loss durability test.
 */
class VoiceAssetPublicationFixtureTest {
    private val modelBytes = byteArrayOf(1, 3, 5, 7, 9)
    private val vadBytes = byteArrayOf(2, 4, 6)
    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun actualPrivateFileForceAtomicPairAndVerifiedLoad() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("voiceAssetPublicationFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null)
        val parent = context.filesDir.canonicalFile
        val root = Files.createTempDirectory(parent.toPath(), "voice-assets-synthetic-").toFile()
        val symlinkRoot = Files.createTempDirectory(parent.toPath(), "voice-assets-synthetic-").toFile()
        check(root.parentFile == parent && symlinkRoot.parentFile == parent)
        val folder = File(root, VoiceArtifactAdmission.DIRECTORY)
        val model = PinnedVoiceArtifact(
            VoiceAssetKind.WHISPER_SMALL, "fixture/model", "a".repeat(40),
            "fixture-small.bin", modelBytes.size.toLong(), sha(modelBytes)
        )
        val vad = PinnedVoiceArtifact(
            VoiceAssetKind.SILERO_VAD, "fixture/vad", "b".repeat(40),
            "fixture-vad.bin", vadBytes.size.toLong(), sha(vadBytes)
        )
        val store = VoiceAssetStore(model, vad)
        val entered = CountDownLatch(1)
        val allowModel = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply {
            putString("voice_asset_publication", stage)
        })
        try {
            val installed = executor.submit(Callable {
                store.installPrivatePair(root, true, VoiceAssetInstallRequest(), {
                    // VAD staged and file force returned; model input not
                    // opened yet. Actual final pair must still be invisible.
                    entered.countDown()
                    check(allowModel.await(10, TimeUnit.SECONDS))
                    modelBytes.inputStream()
                }, { vadBytes.inputStream() })
            })
            check(entered.await(10, TimeUnit.SECONDS)) { "Provider stage did not reach model input" }
            check(!folder.exists())
            check(VoiceArtifactAdmission(model, vad).inspect(root, true) == VoiceArtifactStatus.Missing(vad.kind))
            check(store.acquireVerifiedLoad(root, true) == VoiceAssetLoadAdmission.Busy)
            evidence("actual_private_writer_stage_invisible_load_busy")
            allowModel.countDown()
            check(installed.get(20, TimeUnit.SECONDS) == VoiceAssetInstallOutcome.Installed) {
                "Private forced atomic pair publication failed"
            }
            check(root.list()!!.toList() == listOf(VoiceArtifactAdmission.DIRECTORY))
            check(folder.isDirectory)
            check(File(folder, model.filename).readBytes().contentEquals(modelBytes))
            check(File(folder, vad.filename).readBytes().contentEquals(vadBytes))
            evidence("actual_nofollow_filechannel_force_atomic_pair_published")

            val lease = (store.acquireVerifiedLoad(root, true) as VoiceAssetLoadAdmission.Ready).lease
            try {
                check(lease.isActiveOnCurrentWorker())
                check(lease.modelFile().readBytes().contentEquals(modelBytes))
                check(lease.vadFile().readBytes().contentEquals(vadBytes))
                check(store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                    { error("overwrite while load") }, { error("overwrite while load") }) == VoiceAssetInstallOutcome.Busy)
            } finally {
                // This fixture never opens a native context.
                check(lease.finish(confirmedReleased = true))
            }
            check(store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                { error("overwrite existing") }, { error("overwrite existing") }) == VoiceAssetInstallOutcome.AlreadyInstalled)
            check(File(folder, model.filename).readBytes().contentEquals(modelBytes))
            check(File(folder, vad.filename).readBytes().contentEquals(vadBytes))
            evidence("actual_verified_load_lease_released_existing_pair_preserved")

            // A symlink to our synthetic pair must not become another valid
            // target or allow an overwrite via the alternate path.
            val link = File(symlinkRoot, VoiceArtifactAdmission.DIRECTORY)
            Files.createSymbolicLink(link.toPath(), folder.toPath())
            check(store.acquireVerifiedLoad(symlinkRoot, true) ==
                VoiceAssetLoadAdmission.Invalid(VoiceArtifactStatus.InvalidPath))
            check(store.installPrivatePair(symlinkRoot, true, VoiceAssetInstallRequest(),
                { error("overwrite symlink") }, { error("overwrite symlink") }) ==
                VoiceAssetInstallOutcome.ExistingDestination(VoiceArtifactStatus.InvalidPath))
            check(Files.isSymbolicLink(link.toPath()))
            check(File(folder, model.filename).readBytes().contentEquals(modelBytes))
            check(network.activeNetwork == null)
            evidence("actual_symlink_target_rejected_no_model_no_network")
        } finally {
            allowModel.countDown()
            executor.shutdownNow()
            // Disposable emulator only; remove exact known synthetic paths
            // on successful drain, never traverse a symlink or delete
            // unknown stage children recursively.
            if (executor.awaitTermination(10, TimeUnit.SECONDS)) {
                val link = File(symlinkRoot, VoiceArtifactAdmission.DIRECTORY)
                if (Files.isSymbolicLink(link.toPath())) Files.deleteIfExists(link.toPath())
                if (folder.canonicalFile == folder && folder.isDirectory && !Files.isSymbolicLink(folder.toPath())) {
                    for (name in listOf(model.filename, vad.filename)) {
                        val file = File(folder, name)
                        if (file.canonicalFile == file && file.isFile && !Files.isSymbolicLink(file.toPath())) {
                            Files.deleteIfExists(file.toPath())
                        }
                    }
                    if (folder.list()?.isEmpty() == true) Files.deleteIfExists(folder.toPath())
                }
                if (root.list()?.isEmpty() == true) Files.deleteIfExists(root.toPath())
                if (symlinkRoot.list()?.isEmpty() == true) Files.deleteIfExists(symlinkRoot.toPath())
            }
        }
    }
}
