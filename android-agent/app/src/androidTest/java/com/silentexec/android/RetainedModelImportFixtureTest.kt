package com.silentexec.android

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** Actual staged, small synthetic file copy across recreation; never valid model inference. */
class RetainedModelImportFixtureTest {
    @Test fun retainedCopySurvivesRecreationAndStaleSelectionOrRetirementCannotAutoLoad() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("retainedModelImportFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val offlineDeadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < offlineDeadline) SystemClock.sleep(100)
        assertNull(connectivity.activeNetwork)
        val settings = AppSettings(context)
        val originalFile = settings.activeModelFile
        val originalPreset = settings.providerPreset
        val originalSource = settings.inferenceSource
        val sourceDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tag = UUID.randomUUID().toString()
        // Under the existing 5MiB loader minimum: actual copy, not a real model.
        val bytes = ByteArray(128 * 1024) { (it % 251).toByte() }
        val sources = (1..5).map { File(sourceDir, "retained-import-$tag-$it.gguf").apply { writeBytes(bytes) } }
        val uris = sources.map { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }
        val started = List(5) { CountDownLatch(1) }
        val release = List(5) { CountDownLatch(1) }
        val opens = List(5) { AtomicInteger(0) }
        val busyLeases = mutableListOf<CompletableDeferred<Unit>>()
        var owner: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        lateinit var modelDir: File
        var cleanupDir: File? = null
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("retained_model_import", value) })
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                inst.runOnMainSync { ready = condition() }
                if (ready) return
                SystemClock.sleep(50)
            }
            throw AssertionError(label)
        }
        fun installed(index: Int) = File(modelDir, sources[index].name)
        fun stagedFiles() = File(modelDir, ".model-import-staging").listFiles()
            ?.filter { it.name.startsWith("incoming-") && it.name.endsWith(".part") }.orEmpty()
        fun gatedResolverStream(index: Int): InputStream {
            opens[index].incrementAndGet()
            val actual = checkNotNull(context.contentResolver.openInputStream(uris[index]))
            return object : FilterInputStream(actual) {
                var reads = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (++reads == 2) {
                        started[index].countDown()
                        check(release[index].await(45, TimeUnit.SECONDS)) { "Synthetic reader not released" }
                    }
                    return super.read(buffer, offset, minOf(length, 1024))
                }
            }
        }
        fun start(index: Int) {
            inst.runOnMainSync {
                assertTrue(vm.startModelImport(context, uris[index], settings.modelSelectionStamp()) { gatedResolverStream(index) })
                assertTrue(vm.isModelImportTransferBusy())
                assertFalse(vm.agentModelWork.hasOutstandingWork())
            }
            assertTrue(started[index].await(15, TimeUnit.SECONDS))
            await("Real staged bytes unavailable") {
                stagedFiles().any { it.length() > 0 } && !installed(index).exists()
            }
        }
        fun recreate(old: MainActivity): MainActivity {
            inst.runOnMainSync { old.recreate() }
            await("No recreated admitted Activity") {
                MainActivity.activeInstance?.let { it !== old && !it.isDestroyed } == true
            }
            val next = checkNotNull(MainActivity.activeInstance)
            owner = next
            inst.runOnMainSync { assertSame(vm, ViewModelProvider(next)[SilentExecSessionViewModel::class.java]) }
            return next
        }
        try {
            owner = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val first = checkNotNull(owner)
            inst.runOnMainSync {
                // Start with no existing selected model, no Cloud runtime.
                settings.activeModelFile = ""
                settings.providerPreset = "LOCAL_GGUF"
                settings.inferenceSource = InferenceSource.OFFLINE
                vm = ViewModelProvider(first)[SilentExecSessionViewModel::class.java]
                modelDir = vm.modelDownloader(context).modelsDir
                cleanupDir = modelDir
                assertTrue(sources.none { File(modelDir, it.name).exists() })
            }
            await("Runtime must be admitted and idle") { vm.hasRuntimeAdmission() && !vm.agentModelWork.hasOutstandingWork() }
            val initialStamp = settings.modelSelectionStamp()
            start(0)
            val second = recreate(first)
            inst.runOnMainSync {
                assertTrue(vm.isModelImportTransferBusy())
                assertFalse(vm.agentModelWork.hasOutstandingWork())
                assertFalse(vm.startModelImport(context, uris[0], settings.modelSelectionStamp()) {
                    error("Duplicate import opened its source")
                })
                assertFalse(installed(0).exists())
            }
            val chatBusy = CompletableDeferred<Unit>().also { busyLeases.add(it) }
            inst.runOnMainSync {
                // Actual process worker reservation, but no model inference.
                assertTrue(vm.chatModelWork.track(chatBusy))
                vm.uiState.isRunning = true
            }
            release[0].countDown()
            await("Completed real provider stage was lost instead of retained") {
                vm.modelImportWaiting.value && !vm.isModelImportTransferBusy() &&
                    stagedFiles().singleOrNull()?.length() == bytes.size.toLong() && !installed(0).exists()
            }
            inst.runOnMainSync {
                assertTrue(vm.chatModelWork.hasOutstandingWork())
                assertFalse(vm.agentModelWork.hasOutstandingWork())
                assertFalse(vm.startModelImport(context, uris[0], settings.modelSelectionStamp()) {
                    error("Waiting import recopy attempted")
                })
            }
            chatBusy.complete(Unit)
            await("Worker lease did not return") { !vm.chatModelWork.hasOutstandingWork() }
            inst.waitForIdleSync()
            assertTrue(vm.modelImportWaiting.value)
            assertFalse(installed(0).exists())
            assertEquals(1, opens[0].get())
            inst.runOnMainSync { vm.uiState.isRunning = false }
            await("Current successor did not acknowledge installed model") {
                installed(0).isFile && settings.activeModelFile == sources[0].name &&
                    vm.modelImportOutcome.value == null && !vm.agentModelWork.hasOutstandingWork()
            }
            assertArrayEquals(bytes, installed(0).readBytes())
            assertTrue(stagedFiles().isEmpty())
            inst.runOnMainSync {
                assertEquals(sources[0].name, vm.uiState.activeModelFile)
                assertEquals(initialStamp.revision + 1L, settings.modelSelectionStamp().revision)
                assertNull(vm.modelImportOutcome.value)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            mark("real_copy_survives_recreate_duplicate_blocked_one_selection")
            assertEquals(1, opens[0].get())
            assertFalse(vm.modelImportWaiting.value)
            mark("prepared_stage_waits_for_worker_and_ui_idle_without_recopy")

            start(1)
            val originalStamp = settings.modelSelectionStamp()
            inst.runOnMainSync {
                // Deliberately emulate another settings writer changing away
                // and back despite the normal UI runtime-busy gate.
                settings.activeModelFile = "other-fixture.gguf"
                settings.activeModelFile = sources[0].name
                assertNotEquals(originalStamp, settings.modelSelectionStamp())
            }
            val third = recreate(second)
            release[1].countDown()
            await("Stale result did not drain and acknowledge") {
                installed(1).isFile && vm.modelImportOutcome.value == null &&
                    !vm.agentModelWork.hasOutstandingWork()
            }
            assertArrayEquals(bytes, installed(1).readBytes())
            inst.runOnMainSync {
                assertEquals(sources[0].name, settings.activeModelFile)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            val fourth = recreate(third)
            await("Acknowledged result unexpectedly reappeared or local card missing") {
                vm.modelImportOutcome.value == null && settings.activeModelFile == sources[0].name &&
                    vm.uiState.models.any { it.release.filename == sources[1].name &&
                        it.isDownloaded && !it.isActive && it.release.downloadUrl.isBlank() }
            }
            mark("stale_away_back_epoch_installed_only_no_replay")
            mark("installed_non_catalog_model_has_local_only_card_state")

            fun retireAndAcquireWhileProviderBlocked(old: MainActivity): MainActivity {
                val retiredVm = vm
                inst.runOnMainSync { old.finish() }
                await("Old owner did not retire") { !retiredVm.hasRuntimeAdmission() }
                assertFalse(retiredVm.agentModelWork.hasOutstandingWork())
                val successor = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                owner = successor
                await("Successor blocked by isolated provider transfer") {
                    vm = ViewModelProvider(successor)[SilentExecSessionViewModel::class.java]
                    MainActivity.activeInstance === successor && vm !== retiredVm && vm.hasRuntimeAdmission()
                }
                inst.runOnMainSync {
                    assertTrue(vm.isModelImportTransferBusy())
                    assertFalse(vm.agentModelWork.hasOutstandingWork())
                    assertFalse(vm.startModelImport(context, uris[0], settings.modelSelectionStamp()) {
                        error("A second provider opened while the first was blocked")
                    })
                }
                return successor
            }

            start(2)
            val fifth = retireAndAcquireWhileProviderBlocked(fourth)
            assertFalse(installed(2).exists())
            release[2].countDown()
            await("Cancelled retired read did not return") {
                !vm.isModelImportTransferBusy() && stagedFiles().isEmpty()
            }
            assertFalse(installed(2).exists())
            assertNull(vm.modelImportOutcome.value)
            assertEquals(sources[0].name, settings.activeModelFile)
            mark("blocked_provider_read_retirement_allows_new_owner_no_publish")

            // Deterministic metadata-call seam: a provider may block even
            // before creating staging bytes or opening the input stream.
            inst.runOnMainSync {
                assertTrue(vm.startModelImport(context, uris[3], settings.modelSelectionStamp(),
                    displayNameForTest = {
                        started[3].countDown()
                        check(release[3].await(45, TimeUnit.SECONDS)) { "Synthetic metadata call not released" }
                        sources[3].name
                    },
                    openInputForTest = { error("Retired metadata call opened input") }))
            }
            assertTrue(started[3].await(15, TimeUnit.SECONDS))
            assertTrue(stagedFiles().isEmpty())
            retireAndAcquireWhileProviderBlocked(fifth)
            release[3].countDown()
            await("Cancelled retired metadata call did not return") { !vm.isModelImportTransferBusy() }
            assertFalse(installed(3).exists())
            assertTrue(stagedFiles().isEmpty())
            assertNull(vm.modelImportOutcome.value)
            assertEquals(sources[0].name, settings.activeModelFile)
            assertNull(connectivity.activeNetwork)
            mark("blocked_provider_metadata_retirement_allows_new_owner_no_publish")

            // Retire a CURRENT owner after full staging, but before install
            // admission. Its exact retained stage must disappear, not publish
            // when the independently held work reservation finally returns.
            start(4)
            val held = CompletableDeferred<Unit>().also { busyLeases.add(it) }
            inst.runOnMainSync { assertTrue(vm.agentModelWork.track(held)) }
            release[4].countDown()
            await("Fully copied stage did not wait for held worker") {
                vm.modelImportWaiting.value && !vm.isModelImportTransferBusy() &&
                    stagedFiles().singleOrNull()?.length() == bytes.size.toLong()
            }
            val retiredPreparedVm = vm
            inst.runOnMainSync { checkNotNull(owner).finish() }
            await("Retired prepared stage was not discarded") {
                !retiredPreparedVm.hasRuntimeAdmission() && !retiredPreparedVm.modelImportWaiting.value &&
                    stagedFiles().isEmpty() && !installed(4).exists()
            }
            assertTrue(retiredPreparedVm.agentModelWork.hasOutstandingWork())
            held.complete(Unit)
            val newOwner = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            owner = newOwner
            await("Successor did not acquire after real held lease returned") {
                vm = ViewModelProvider(newOwner)[SilentExecSessionViewModel::class.java]
                vm !== retiredPreparedVm && MainActivity.activeInstance === newOwner && vm.hasRuntimeAdmission()
            }
            assertFalse(installed(4).exists())
            assertTrue(stagedFiles().isEmpty())
            assertEquals(sources[0].name, settings.activeModelFile)
            assertEquals(1, opens[4].get())
            mark("retired_prepared_stage_is_discarded_never_published")
        } finally {
            busyLeases.forEach { it.complete(Unit) }
            release.forEach { it.countDown() }
            owner?.let { last -> inst.runOnMainSync { if (!last.isDestroyed) last.finish() } }
            settings.activeModelFile = originalFile
            settings.providerPreset = originalPreset
            settings.inferenceSource = originalSource
            sources.forEach { it.delete() }
            cleanupDir?.let { dir -> sources.forEach { File(dir, it.name).delete() } }
        }
    }
}
