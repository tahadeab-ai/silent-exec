package com.silentexec.android.net

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class OtaCacheOwnershipTest {
    @get:Rule val temp = TemporaryFolder()
    private val manifest = OtaManifest("6.9.0", 35, "v6.9.0-android",
        OtaManifest.REPO + "/releases/download/v6.9.0-android/" + OtaManifest.APK_NAME, 4, "a".repeat(64), "")

    @Test fun exactOwnedFilesRetireAfterCancellationAtMoveBoundary() = runBlocking {
        val cache = OtaCacheOwnership(temp.root)
        val stage = cache.newStage(manifest)
        val owned = listOf(stage.part, stage.ready)
        val moved = CompletableDeferred<Unit>()
        val worker = launch {
            try {
                withContext(Dispatchers.IO) {
                    stage.part.writeText("data")
                    Files.move(stage.part.toPath(), stage.ready.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    moved.complete(Unit)
                    awaitCancellation()
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    assertTrue(cache.deleteUnhanded(owned).isEmpty())
                }
            }
        }
        moved.await()
        assertTrue(stage.ready.exists())
        worker.cancelAndJoin()
        assertFalse(stage.part.exists())
        assertFalse(stage.ready.exists())
        assertEquals(0, cache.countStages())
    }

    @Test fun cleanupFailureRetainsExactPathAndRetryNeverDeletesProtectedHandoff() {
        var fail = true
        val cache = OtaCacheOwnership(temp.root) { file -> if (fail) false else file.delete() }
        val stage = cache.newStage(manifest)
        stage.ready.writeText("data")
        val protected = cache.handoff(manifest).apply { writeText("installer") }
        val unrelated = java.io.File(temp.root, "ota-unrecognized.apk").apply { writeText("unknown") }
        val unresolved = cache.deleteUnhanded(listOf(stage.ready))
        assertEquals(listOf(stage.ready), unresolved)
        assertTrue(stage.ready.exists())
        fail = false
        assertTrue(cache.deleteUnhanded(unresolved).isEmpty())
        assertFalse(stage.ready.exists())
        assertEquals(listOf(protected, unrelated), cache.deleteUnhanded(listOf(protected, unrelated)))
        assertTrue(protected.exists())
        assertTrue(unrelated.exists())
        assertEquals(2, cache.countStages())
    }

    @Test fun danglingSymlinkIsNotSilentlyCountedAsCleaned() {
        val cache = OtaCacheOwnership(temp.root)
        val stage = cache.newStage(manifest)
        val missing = java.io.File(temp.root, "missing-target")
        Files.createSymbolicLink(stage.part.toPath(), missing.toPath())
        assertEquals(listOf(stage.part), cache.deleteUnhanded(listOf(stage.part)))
        assertTrue(Files.isSymbolicLink(stage.part.toPath()))
        assertFalse(missing.exists())
        // Test-owned fixture cleanup only.
        Files.delete(stage.part.toPath())
    }

    @Test fun unresolvedInstallerNeverClaimsProtectedCapacity() {
        val cache = OtaCacheOwnership(temp.root)
        repeat(4) { index ->
            val release = manifest.copy(versionCode = 35 + index)
            val stage = cache.newStage(release)
            stage.ready.writeText("data")
            assertNull(cache.resolveThenProtect<String>(stage.ready, release, false) { target ->
                assertEquals(cache.handoff(release), target)
                assertFalse(target.exists())
                null
            })
            assertTrue(stage.ready.exists())
            assertFalse(cache.handoff(release).exists())
            assertTrue(cache.deleteUnhanded(listOf(stage.ready)).isEmpty())
            assertEquals(0, cache.countStages())
        }
    }

    @Test fun resolvedInstallerPromotesOnlyAfterResolutionAndReusesExactProtectedPath() {
        val cache = OtaCacheOwnership(temp.root)
        val stage = cache.newStage(manifest)
        stage.ready.writeText("data")
        val selected = cache.resolveThenProtect(stage.ready, manifest, false) { target ->
            assertFalse(target.exists())
            assertTrue(stage.ready.exists())
            "trusted"
        }!!
        assertEquals(cache.handoff(manifest), selected.first)
        assertEquals("trusted", selected.second)
        assertFalse(stage.ready.exists())
        assertEquals("data", selected.first.readText())
        assertNull(cache.resolveThenProtect<String>(selected.first, manifest, true) { null })
        assertTrue(selected.first.exists())
        assertEquals(selected, cache.resolveThenProtect(selected.first, manifest, true) { "trusted" })
    }

    @Test fun processMaintenanceSeparatesUnhandedAndPotentialInstallerFiles() {
        val cache = OtaCacheOwnership(temp.root)
        val stage = cache.newStage(manifest)
        stage.part.writeText("data")
        val protected = cache.handoff(manifest).apply { writeText("installer") }
        assertEquals(listOf(stage.part), cache.unhandedFromPriorProcess())
        assertTrue(cache.obsoleteProtected(34).isEmpty())
        val obsolete = cache.obsoleteProtected(35).single()
        assertEquals(protected, obsolete.file)
        assertEquals(35L, obsolete.code)
        assertEquals(manifest.sha256, obsolete.hash)
        // Classification alone does not delete protected file; real identity
        // proof is the caller's independent prerequisite.
        assertTrue(protected.exists())
    }
}
