package com.silentexec.android

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.os.Bundle
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** Real MainActivity + strict accessibility foreground + absent WhatsApp, only on the opt-in disposable CI emulator. */
class SearchAdmissionFixtureTest {
    // The exact pre-modelFree schema reads only the old SharedPreferences key.
    // Unknown JSON fields were ignored by that version.
    @Serializable
    private data class LegacyCheckpoint(
        val goal: String,
        val workingMemory: AgentWorkingMemory,
        val stepHistory: List<String> = emptyList(),
        val updatedAtMs: Long = System.currentTimeMillis(),
        val checkpointId: String? = null
    )

    private fun verifyCheckpointHandback(context: Context) {
        val prefs = context.getSharedPreferences("silentexec_task_state", Context.MODE_PRIVATE)
        val legacyKey = "active_task_json"
        val localKey = "active_model_free_task_v1_json"
        val schema = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val old = TaskStateStore.load(context)
        val goal = "Open WhatsApp and search for synthetic fixture"
        val local = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "local-fixture", modelFree = true)
        val ordinary = local.copy(goal = "Synthetic ordinary fixture", checkpointId = "ordinary-fixture", modelFree = false)
        fun oldReader(): LegacyCheckpoint? = prefs.getString(legacyKey, null)?.let {
            schema.decodeFromString<LegacyCheckpoint>(it)
        }
        try {
            TaskStateStore.clear(context)
            TaskStateStore.save(context, ordinary)
            assertEquals(ordinary.goal, oldReader()?.goal)
            assertEquals(ordinary.checkpointId, oldReader()?.checkpointId)
            assertFalse(prefs.contains(localKey))
            TaskStateStore.save(context, local)
            assertNull("Older schema must not see the local-only goal", oldReader())
            assertEquals(local, TaskStateStore.load(context))
            assertFalse(TaskStateStore.clearIfCurrent(context, ordinary))
            assertFalse(TaskStateStore.clearIfCurrent(context, local.copy(modelFree = false)))
            assertEquals(local, TaskStateStore.load(context))
            // Old-build ordinary write wins after handback and retires the
            // dormant local slot. The old writer cannot know the new key.
            val oldWrite = LegacyCheckpoint(ordinary.goal, ordinary.workingMemory,
                ordinary.stepHistory, ordinary.updatedAtMs, ordinary.checkpointId)
            assertTrue(prefs.edit().putString(legacyKey, schema.encodeToString(oldWrite)).commit())
            assertEquals(ordinary, TaskStateStore.load(context))
            assertFalse(prefs.contains(localKey))
            assertFalse(TaskStateStore.clearIfCurrent(context, local))
            assertTrue(TaskStateStore.clearIfCurrent(context, ordinary))
            assertNull(oldReader())
            assertNull(TaskStateStore.load(context))
            // Simulate the unreleased candidate that saved modelFree in the
            // old slot: first new-build load migrates it atomically.
            assertTrue(prefs.edit().putString(legacyKey, schema.encodeToString(local)).commit())
            assertEquals(local.goal, oldReader()?.goal)
            assertEquals(local, TaskStateStore.load(context))
            assertNull(oldReader())
            assertTrue(TaskStateStore.clearIfCurrent(context, local))
            assertFalse(prefs.contains(localKey))
            assertNull(TaskStateStore.load(context))

            // Reproduce SharedPreferences' memory-first failure semantics:
            // the injected adapter applies the editor but reports failure.
            // Subsequent production reads must not offer this checkpoint.
            assertTrue(prefs.edit().putString(legacyKey, schema.encodeToString(local)).commit())
            assertNull(TaskStateStore.loadFromPreferences(prefs) { editor ->
                assertTrue(editor.commit())
                false
            })
            assertFalse(prefs.contains(legacyKey))
            assertTrue(prefs.contains(localKey))
            assertNull("A failed migration must stay blocked in the process", TaskStateStore.load(context))
            assertFalse(TaskStateStore.clearIfCurrent(context, local))
            val replacement = local.copy(goal = "Synthetic replacement", checkpointId = "local-replacement")
            // A failed replacement before the memory write must not resurrect A.
            TaskStateStore.saveToPreferences(prefs, replacement) { false }
            assertNull("Failed pre-write save must retain the local fence", TaskStateStore.load(context))
            // The same replacement can enter SharedPreferences' process map
            // even though commit reports failure. That B is also quarantined.
            TaskStateStore.saveToPreferences(prefs, replacement) { editor ->
                assertTrue(editor.commit())
                false
            }
            assertEquals(replacement, schema.decodeFromString<PersistedTaskState>(checkNotNull(prefs.getString(localKey, null))))
            assertNull("Failed replacement must not become resumable", TaskStateStore.load(context))
            assertFalse(TaskStateStore.clearIfCurrent(context, replacement))
            TaskStateStore.saveToPreferences(prefs, local) { editor ->
                assertTrue(editor.commit())
                throw IllegalStateException("Synthetic persistence failure")
            }
            assertNull("Throwing commit must retain the local fence", TaskStateStore.load(context))
            TaskStateStore.save(context, replacement)
            assertEquals("An explicit successful save restores resumability", replacement, TaskStateStore.load(context))
            assertTrue(TaskStateStore.clearIfCurrent(context, replacement))
            assertNull(TaskStateStore.load(context))
            // Successful ordinary save deliberately retires the local fence.
            TaskStateStore.saveToPreferences(prefs, replacement) { editor ->
                assertTrue(editor.commit())
                false
            }
            assertNull(TaskStateStore.load(context))
            TaskStateStore.save(context, ordinary)
            assertEquals(ordinary, TaskStateStore.load(context))
            TaskStateStore.save(context, local)
            assertEquals(local, TaskStateStore.load(context))
            assertTrue(TaskStateStore.clearIfCurrent(context, local))
            assertNull(TaskStateStore.load(context))
        } finally {
            if (old == null) TaskStateStore.clear(context) else TaskStateStore.save(context, old)
        }
    }

    @Test fun bilingualSearchMissingAppAndPreviewWithoutModel() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("searchAdmissionFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val model = "ci-missing-fastpath-" + java.util.UUID.randomUUID() + ".gguf"
        val file = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, model)
        assertFalse(file.exists())
        val serviceComponent = ComponentName(context, SilentExecAccessibilityService::class.java)
        val a11y = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
        fun shell(command: String): String = automation.executeShellCommand(command).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        assertTrue("Expected disposable emulator service state", originalServices in listOf("", "null"))
        // UiAutomation itself can set ACCESSIBILITY_ENABLED to 1 even when
        // no persistent accessibility service is enabled. Require the empty
        // service list above, not a false global accessibility flag.
        assertTrue("Unexpected accessibility flag", originalEnabled in listOf("", "null", "0", "1"))
        var serviceModified = false
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel

        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("search_admission", value) })
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun foreground(): String = automation.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun backToHost() {
            shell("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
            await("SilentExec not foreground") { foreground() == context.packageName }
            await("Active launch observer could not verify host") {
                var packageName: String? = null
                inst.runOnMainSync {
                    packageName = SilentExecAccessibilityService.get()?.observeDeterministicSearch()?.packageName
                }
                packageName == context.packageName
            }
        }
        try {
            verifyCheckpointHandback(context)
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = model
            settings.fastRouterEnabled = true
            settings.executionMode = ExecutionMode.INTERACTIVE
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            // am instrument restarts the target process. Enabling the service before that
            // restart races Android's service binding and can leave it disconnected.
            // Enable only now, after UiAutomation requested DONT_SUPPRESS and the app launched.
            fun isOurService(info: AccessibilityServiceInfo): Boolean {
                val service = info.resolveInfo?.serviceInfo ?: return false
                return ComponentName(service.packageName, service.name) == serviceComponent
            }
            assertTrue("Fixture service is not installed", a11y.installedAccessibilityServiceList.any(::isOurService))
            serviceModified = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(serviceComponent.flattenToString(), shell("settings get secure enabled_accessibility_services"))
            assertEquals("1", shell("settings get secure accessibility_enabled"))
            await("AccessibilityManager did not enable fixture service") {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any(::isOurService)
            }
            mark("service_enabled_after_instrumentation_start")
            await("Accessibility service not connected in target process", 30_000) {
                var connected = false
                inst.runOnMainSync { connected = SilentExecAccessibilityService.get() != null }
                connected
            }
            mark("service_bound_in_target_process")
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            backToHost()

            // Exercise MainActivity admission with an actual retained work
            // lease. No task or external action can begin while it is held.
            inst.runOnMainSync {
                val chatLease = CompletableDeferred<Unit>()
                val mutationLease = CompletableDeferred<Unit>()
                vm.chatState.composerText = "owned fixture draft"
                vm.chatModelWork.track(chatLease)
                try {
                    assertFalse(launched.tryStartFloatingAgentGoal("Open Settings"))
                    assertFalse(vm.uiState.isRunning)
                    assertEquals("owned fixture draft", vm.chatState.composerText)
                } finally {
                    chatLease.complete(Unit)
                }
                vm.agentModelWork.track(mutationLease)
                val originalMessages = vm.chatState.messages.toList()
                val fixtureMessages = listOf(
                    ChatMessage(role = ChatRole.USER, content = "Synthetic prompt"),
                    ChatMessage(role = ChatRole.ASSISTANT, content = "Synthetic answer")
                )
                try {
                    assertFalse(launched.tryStartFloatingAgentGoal("Open Settings"))
                    assertFalse(vm.uiState.isRunning)
                    assertEquals("owned fixture draft", vm.chatState.composerText)
                    vm.uiState.activeTab = AgentTab.SETTINGS
                    vm.chatState.messages.clear()
                    vm.chatState.messages.addAll(fixtureMessages)
                    launched.runModelSpeedTest()
                    launched.regenerateChatMessage(fixtureMessages.last().id)
                    assertEquals(AgentTab.SETTINGS, vm.uiState.activeTab)
                    assertEquals(fixtureMessages, vm.chatState.messages.toList())
                    assertEquals("owned fixture draft", vm.chatState.composerText)
                    assertFalse(vm.chatState.isStreaming)
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                } finally {
                    mutationLease.complete(Unit)
                    vm.chatState.messages.clear()
                    vm.chatState.messages.addAll(originalMessages)
                    vm.uiState.activeTab = AgentTab.AGENT
                    vm.chatState.composerText = ""
                    vm.uiState.traceItems.clear()
                }
            }

            fun runGoal(goal: String, arabic: Boolean, mode: ExecutionMode, expected: AgentCompletionSource?) {
                inst.runOnMainSync {
                    settings.executionMode = mode
                    vm.uiState.isArabic = arabic
                    vm.uiState.traceItems.clear()
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    CrashDiagnosticStore.clearEvents()
                    assertTrue(launched.tryStartFloatingAgentGoal(goal))
                }
                await("Agent failed to terminate") {
                    var done = false
                    inst.runOnMainSync {
                        done = !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork()
                    }
                    done
                }
                inst.runOnMainSync {
                    val traces = vm.uiState.traceItems.toList()
                    val errors = traces.filterIsInstance<TraceItem.Error>()
                    val summaries = traces.filterIsInstance<TraceItem.Summary>()
                    val actions = traces.filterIsInstance<TraceItem.ActionResult>()
                    assertEquals(1, actions.size)
                    if (expected == null) {
                        assertTrue("Missing application must fail", errors.isNotEmpty())
                        assertTrue("Missing exact package", errors.any { it.message.contains("not found", ignoreCase = true) })
                        assertTrue(summaries.isEmpty())
                        assertFalse(actions.single().success)
                    } else {
                        assertTrue("Agent error: ${errors.map { it.message }}", errors.isEmpty())
                        val summary = summaries.single()
                        assertEquals(expected, summary.source)
                        assertEquals(1, summary.stepsTaken)
                        assertTrue(actions.single().success)
                    }
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "AGENT_STEP", "LLAMA_INFER", "AGENT_OUTPUT")
                    assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
                    assertFalse(file.exists())
                }
            }

            // The app is deliberately absent: prove routing happens before model
            // admission and that no actual WhatsApp or third-party app is used.
            assertFalse(shell("pm path com.whatsapp").contains("package:"))
            runGoal("Open WhatsApp and search for Ahmed", false, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("english_compound_preview_without_model")
            runGoal("Open WhatsApp and search for Ahmed", false, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("english_compound_missing_exact_package_without_model")
            runGoal("افتح واتساب وابحث عن أحمد", true, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("arabic_compound_preview_without_model")
            runGoal("افتح واتساب وابحث عن أحمد", true, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("arabic_compound_missing_exact_package_without_model")

            // Create an app-owned legacy-only file after the first Activity
            // startup. Hold a real retained lease across recreation: the file
            // must not move until the old owner drains, then recover without
            // another Activity restart or a model load.
            val legacyDir = java.io.File(context.filesDir, "models")
            val targetDir = com.silentexec.android.net.ModelDownloader.resolveModelsDir(context)
            assertNotEquals(legacyDir.absolutePath, targetDir.absolutePath)
            assertTrue(legacyDir.isDirectory || legacyDir.mkdirs())
            val legacy = java.io.File(legacyDir, "ci-legacy-${java.util.UUID.randomUUID()}.gguf")
            val target = java.io.File(targetDir, legacy.name)
            val bytes = byteArrayOf(7, 31, 99, 0, 23, 127)
            val retainedLease = CompletableDeferred<Unit>()
            val interruptedReply = ChatMessage(role = ChatRole.ASSISTANT, content = "Synthetic partial reply", isStreaming = true)
            var successor: MainActivity? = null
            var recreationRequested = false
            try {
                assertFalse(target.exists())
                legacy.writeBytes(bytes)
                inst.runOnMainSync {
                    assertTrue(vm.chatModelWork.track(retainedLease))
                    vm.chatState.beginStreamingReply(interruptedReply)
                    recreationRequested = true
                    launched.recreate()
                }
                await("Recreated Activity did not start") {
                    var current: MainActivity? = null
                    inst.runOnMainSync { current = MainActivity.activeInstance }
                    current != null && current !== launched
                }
                inst.runOnMainSync {
                    val current = checkNotNull(MainActivity.activeInstance)
                    activity = current
                    successor = current
                    assertSame(vm, ViewModelProvider(current)[SilentExecSessionViewModel::class.java])
                    assertFalse(vm.chatState.isStreaming)
                    val partial = vm.chatState.messages.single { it.id == interruptedReply.id }
                    assertEquals(interruptedReply.content, partial.content)
                    assertFalse(partial.isStreaming)
                    assertFalse(current.tryStartFloatingAgentGoal("Open Settings"))
                }
                mark("recreated_chat_releases_owned_partial_reply")
                SystemClock.sleep(750)
                assertTrue("Migration moved a file while a retained owner was busy", legacy.isFile)
                assertFalse(target.exists())
                mark("legacy_migration_waits_for_retained_owner")
                retainedLease.complete(Unit)
                await("Legacy migration did not retry after runtime drain") {
                    target.isFile && !legacy.exists() && target.readBytes().contentEquals(bytes)
                }
                await("Migration coordinator did not complete") {
                    var complete = false
                    inst.runOnMainSync { complete = successor?.legacyMigrationCoordinator?.isCompleted == true }
                    complete && !vm.agentModelWork.hasOutstandingWork()
                }
                inst.runOnMainSync {
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                }
                mark("legacy_migration_recovered_after_owner_drain")
            } finally {
                // Cancel the actual waiting coordinator before releasing the
                // held lease. On early recreation failure we cannot prove a
                // successor is not about to schedule migration; leave only
                // synthetic files in the disposable emulator rather than race.
                val cleanup = runCatching {
                    var coordinator: kotlinx.coroutines.Job? = null
                    inst.runOnMainSync {
                        coordinator = successor?.legacyMigrationCoordinator
                        coordinator?.cancel()
                    }
                    retainedLease.complete(Unit)
                    if (!recreationRequested) true else coordinator?.let { job ->
                        runBlocking { withTimeoutOrNull(15_000) { job.join(); true } } == true
                    } ?: false
                }.getOrDefault(false)
                retainedLease.complete(Unit)
                if (cleanup) {
                    legacy.delete()
                    target.delete()
                } else mark("legacy_fixture_cleanup_deferred")
            }

            // Reproduce a blocking migration that returns after its initiating
            // Activity is cancelled. Use a previously absent catalog filename
            // so the successor's actual model-card inventory is observable;
            // these deliberately tiny fixture bytes are never activated.
            val inventoryCard = com.silentexec.android.net.GitHubReleaseClient.CURATED_EDGE_MODELS.first {
                it.expectedSha256 == null && it.filename != settings.activeModelFile &&
                    !java.io.File(legacyDir, it.filename).exists() && !java.io.File(targetDir, it.filename).exists()
            }
            val oldSourceFile = java.io.File(legacyDir, inventoryCard.filename)
            val newTargetFile = java.io.File(targetDir, inventoryCard.filename)
            val movingStarted = CountDownLatch(1)
            val allowMove = CountDownLatch(1)
            var newest: MainActivity? = null
            var migrationRequested = false
            val movingJob = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                movingStarted.countDown()
                check(allowMove.await(25, TimeUnit.SECONDS))
                com.silentexec.android.net.ModelDownloader.migrateLegacyModels(legacyDir, targetDir)
            }
            try {
                oldSourceFile.writeBytes(bytes)
                inst.runOnMainSync {
                    vm.legacyMigrationJob = movingJob
                    assertTrue(vm.agentModelWork.track(movingJob))
                    movingJob.start()
                }
                assertTrue(movingStarted.await(5, TimeUnit.SECONDS))
                // Cancellation does not interrupt the blocking file operation.
                movingJob.cancel()
                val prior = checkNotNull(activity)
                inst.runOnMainSync {
                    migrationRequested = true
                    prior.recreate()
                }
                await("Successor with in-flight migration did not start") {
                    var found = false
                    inst.runOnMainSync {
                        val current = MainActivity.activeInstance
                        if (current != null && current !== prior) {
                            newest = current
                            activity = current
                            found = current.legacyMigrationCoordinator != null &&
                                vm.uiState.models.any { it.release.filename == inventoryCard.filename && !it.isDownloaded }
                        }
                    }
                    found
                }
                assertFalse(newTargetFile.exists())
                assertFalse(movingJob.isCompleted)
                allowMove.countDown()
                await("Successor retained stale model inventory after cancelled migration") {
                    var downloaded = false
                    inst.runOnMainSync {
                        downloaded = vm.uiState.models.any {
                            it.release.filename == inventoryCard.filename && it.isDownloaded
                        }
                    }
                    downloaded && movingJob.isCompleted && newTargetFile.isFile &&
                        !oldSourceFile.exists() && newTargetFile.readBytes().contentEquals(bytes)
                }
                mark("legacy_inventory_refreshed_by_successor_after_cancelled_move")
            } finally {
                val cleanup = runCatching {
                    var coordinator: kotlinx.coroutines.Job? = null
                    inst.runOnMainSync {
                        coordinator = newest?.legacyMigrationCoordinator
                        coordinator?.cancel()
                    }
                    movingJob.cancel()
                    allowMove.countDown()
                    runBlocking {
                        withTimeoutOrNull(15_000) {
                            movingJob.join()
                            coordinator?.join()
                            true
                        }
                    } == true && (!migrationRequested || coordinator != null)
                }.getOrDefault(false)
                allowMove.countDown()
                if (cleanup) {
                    oldSourceFile.delete()
                    newTargetFile.delete()
                } else mark("legacy_inventory_fixture_cleanup_deferred")
            }

            assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        } finally {
            if (serviceModified) {
                shell("settings delete secure enabled_accessibility_services")
                if (originalEnabled in listOf("0", "1")) shell("settings put secure accessibility_enabled $originalEnabled")
                else shell("settings delete secure accessibility_enabled")
            }
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = originalSource
            settings.activeModelFile = originalModel
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
        }
    }
}
