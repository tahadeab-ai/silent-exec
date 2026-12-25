package com.silentexec.android

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.CompletableDeferred
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.LocalModelPreparation
import com.silentexec.android.ui.awaitLocalModelPreparation
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.LlamaCppRuntime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

class WarmGgufSwitchFixtureTest {
    @Test
    fun warmGgufRejectsMissingSelectionAndLoadsDifferentFile() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertTrue(InstrumentationRegistry.getArguments().getString("warmGgufFixture") == "true")
        assertNull(SilentExecAccessibilityService.get())
        val context = inst.targetContext
        val a = File(context.filesDir, "ci-warm-gguf-a.gguf")
        val b = File(context.filesDir, "ci-warm-gguf-b.gguf")
        val missing = File(context.filesDir, "ci-warm-gguf-missing.gguf")
        assertTrue(a.isFile && b.isFile && !missing.exists())
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)

        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("warm_gguf", value) })
        val runtime = OnDeviceLlamaEngine(context)
        runtime.configuredContextSize = 2048
        runtime.configuredKvQuant = KvCacheQuant.FP16

        fun prepare(target: File): Result<Unit> {
            val outcome = AtomicReference<Result<Unit>>()
            val done = CountDownLatch(1)
            runtime.setModelFile(target, 2)
            runtime.loadModelAsync(target, 2) { result ->
                outcome.set(result)
                done.countDown()
            }
            assertTrue("Timed out preparing fixture", done.await(60, TimeUnit.SECONDS))
            return checkNotNull(outcome.get())
        }

        try {
            prepare(a).getOrThrow()
            assertTrue(runtime.isLoadedFor(a) && runtime.nativeGetModelTrainCtx() > 0)
            evidence("native_a_loaded")
            val firstGeneration = runtime.nativeGetLoadedModelGeneration(a.absolutePath)
            assertTrue(firstGeneration > 0L)
            fun rejects(path: File, generation: Long) {
                var tokens = 0
                val output = String(runtime.nativeGenerateStreamWithTemp(
                    "Synthetic fixture", "", 1, 0f, 0, path.absolutePath, generation,
                    OnDeviceLlamaEngine.TokenCallback { tokens++ }
                ), Charsets.UTF_8)
                assertTrue(output.contains("The local chat model changed"))
                assertEquals(0, tokens)
            }

            val ctx = runtime.getActiveContextSize()
            assertEquals(KvCacheQuant.FP16, runtime.loadedKvRequest)
            // Simulate a RAM budget with no fitting context. Exact warm reuse
            // must not consult that budget or change the native generation.
            var budgetCalls = 0
            val reused = runtime.reloadContextConfig(ctx, KvCacheQuant.FP16) { _, _ ->
                budgetCalls++
                null to "Synthetic no-fit RAM"
            }.getOrThrow()
            assertEquals(ctx, reused.first)
            assertNull(reused.second)
            assertEquals(0, budgetCalls)
            assertEquals(firstGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertTrue(runtime.isLoadedFor(a))
            // A different KV request really requires a new allocation, so the
            // same no-fit budget still refuses it without evicting the model.
            assertTrue(runtime.reloadContextConfig(ctx, KvCacheQuant.Q8_0) { _, _ ->
                budgetCalls++
                null to "Synthetic no-fit RAM"
            }.isFailure)
            assertEquals(1, budgetCalls)
            assertEquals(firstGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertEquals(KvCacheQuant.FP16, runtime.loadedKvRequest)
            evidence("matching_context_reused_before_budget")
            val (kvReloadCtx, _) = runtime.reloadContextConfig(ctx, KvCacheQuant.Q8_0).getOrThrow()
            assertEquals(runtime.getActiveContextSize(), kvReloadCtx)
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(ctx, runtime.getActiveContextSize())
            // This records a successful native reload request, not the cache type
            // ultimately selected inside llama.cpp after any native fallback.
            assertEquals(KvCacheQuant.Q8_0, runtime.loadedKvRequest)
            evidence("same_context_kv_request_reloaded")
            assertTrue(runtime.nativeGetLoadedModelGeneration(a.absolutePath) != firstGeneration)
            rejects(a, firstGeneration)
            evidence("same_path_stale_generation_rejected")

            val chatCtx = 6144
            val (chatReloadCtx, _) = runtime.reloadContextConfig(chatCtx, KvCacheQuant.Q8_0).getOrThrow()
            assertEquals(runtime.getActiveContextSize(), chatReloadCtx)
            assertEquals(chatCtx, runtime.getActiveContextSize())
            // A failed native cap reload must stop the Agent before observation
            // or generation, even while the old larger native model survives.
            val largerGeneration = runtime.nativeGetLoadedModelGeneration(a.absolutePath)
            runtime.setModelFile(missing, 2)
            val rejected = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { inferenceSource = InferenceSource.OFFLINE },
                runtimeEngine = LlamaCppRuntime(runtime),
                observer = ScreenObserver { error("Agent observed without a verified context") },
                customDecider = { error("Agent generated without a verified context") }
            ).run("Synthetic model-dependent action") { rejected.add(it) }
            assertTrue(rejected.first() is AgentTraceEvent.Started)
            assertTrue(rejected.last() is AgentTraceEvent.Failed)
            assertEquals(2, rejected.size)
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(chatCtx, runtime.nativeGetActiveCtx())
            assertEquals(largerGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            runtime.setModelFile(a, 2)
            assertTrue(runtime.restoreChatContextAfterAgent())
            assertTrue(runtime.ensureAgentContext4K())
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(4096, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            assertTrue(runtime.restoreChatContextAfterAgent())
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(chatCtx, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            evidence("agent_runtime_context_preserves_chat_request")

            assertTrue(prepare(missing).isFailure)
            assertFalse(runtime.isLoadedFor(missing))
            assertTrue("A missing selection must not evict a valid loaded model", runtime.isLoadedFor(a))
            evidence("missing_rejected_a_retained")

            runtime.unload()
            runtime.configuredContextSize = 2048
            runtime.configuredKvQuant = KvCacheQuant.FP16
            verifyLateNativePreparation(runtime, a, b)
            evidence("timed_out_native_a_completed_before_b")
            assertTrue(runtime.isLoadedFor(b) && runtime.nativeGetModelTrainCtx() > 0)
            assertFalse("Previous model must no longer count as ready", runtime.isLoadedFor(a))
            evidence("native_b_loaded")
            assertEquals(0L, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertTrue(runtime.nativeGetLoadedModelGeneration(b.absolutePath) > firstGeneration)
            rejects(a, firstGeneration)
            evidence("replaced_model_generation_rejected")
            verifyCancellationBeforeNativeEntry(runtime, ::evidence)
        } finally {
            runtime.unload()
        }
        assertFalse(runtime.isLoadedFor(b))
        assertNull(runtime.loadedKvRequest)
        verifyFinalActivityOwnerRetirement(a, ::evidence)
    }

    /**
     * Real retained ViewModels and final Activity destruction. The JNI model
     * load runs on a tracked fixture worker which intentionally has not returned
     * when the original Activity finishes. No simulated native state.
     */
    private fun verifyFinalActivityOwnerRetirement(a: File, evidence: (String) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        fun launch(draft: String? = null): MainActivity = inst.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .apply {
                    if (draft != null) {
                        action = MainActivity.ACTION_EXECUTE_COMMAND
                        putExtra(MainActivity.EXTRA_COMMAND, draft)
                    }
                }
        ) as MainActivity
        // Invoke the actual Activity callback on main, without launching another
        // app or relying on asynchronous singleTop instrumentation delivery.
        val deliverIntent = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
            .apply { isAccessible = true }
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun onMain(condition: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = condition() }
            return result
        }

        val worker = Executors.newSingleThreadExecutor()
        val releaseOld = CountDownLatch(1)
        val loadedOld = CountDownLatch(1)
        val cleanedOld = CountDownLatch(1)
        val cleanedNext = CountDownLatch(1)
        val oldLease = CompletableDeferred<Unit>()
        val nextLease = CompletableDeferred<Unit>()
        val loadResult = AtomicReference<Result<Unit>>()
        var oldActivity: MainActivity? = null
        var nextActivity: MainActivity? = null
        lateinit var oldVm: SilentExecSessionViewModel
        lateinit var nextVm: SilentExecSessionViewModel
        try {
            val old = launch()
            oldActivity = old
            inst.runOnMainSync {
                oldVm = ViewModelProvider(old)[SilentExecSessionViewModel::class.java]
                assertTrue(oldVm.hasRuntimeAdmission())
                oldVm.onClearedHookForTest = { cleanedOld.countDown() }
                oldVm.chatState.composerText = "fixture old draft"
                assertTrue(oldVm.agentModelWork.track(oldLease))
            }
            worker.execute {
                try {
                    val result = runCatching {
                        oldVm.llamaEngine.configuredContextSize = 2048
                        oldVm.llamaEngine.configuredKvQuant = KvCacheQuant.FP16
                        oldVm.llamaEngine.setModelFile(a, 2)
                        oldVm.llamaEngine.loadModelOnCurrentWorker(a, 2).getOrThrow()
                    }
                    loadResult.set(result)
                    loadedOld.countDown()
                    // Deliberately keep the actual worker alive beyond UI destruction.
                    check(releaseOld.await(60, TimeUnit.SECONDS))
                } finally {
                    oldLease.complete(Unit)
                }
            }
            assertTrue("Old actual GGUF load did not return", loadedOld.await(45, TimeUnit.SECONDS))
            checkNotNull(loadResult.get()).getOrThrow()
            assertTrue(oldVm.llamaEngine.isLoadedFor(a))
            val oldGeneration = oldVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath)
            assertTrue(oldGeneration > 0L)
            inst.runOnMainSync { old.finish() }
            await("Old Activity did not finally retire") {
                onMain { old.isDestroyed && !old.isChangingConfigurations && !oldVm.hasRuntimeAdmission() }
            }
            assertEquals(1L, cleanedOld.count)
            assertTrue(oldVm.agentModelWork.hasOutstandingWork())
            // JNI proof probe only: while the tracked worker owns the loaded model,
            // final teardown must not have unloaded its real native context.
            assertTrue(oldVm.llamaEngine.nativeIsLoaded())
            assertEquals(oldGeneration, oldVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))

            val next = launch("fixture waiting first draft")
            nextActivity = next
            inst.runOnMainSync {
                nextVm = ViewModelProvider(next)[SilentExecSessionViewModel::class.java]
                assertTrue(nextVm !== oldVm)
                assertFalse(nextVm.hasRuntimeAdmission())
                assertEquals("fixture waiting first draft", nextVm.chatState.composerText)
                nextVm.chatState.composerText = "fixture replacement draft"
                assertFalse(next.tryStartFloatingAgentGoal("Open Settings"))
                assertFalse(nextVm.agentModelWork.track(nextLease))
                assertEquals("fixture replacement draft", nextVm.chatState.composerText)
                assertFalse(nextVm.uiState.isRunning)
                // Existing unsent draft remains untouched during ownership wait.
                val ignored = Intent(MainActivity.ACTION_EXECUTE_COMMAND)
                    .putExtra(MainActivity.EXTRA_COMMAND, "fixture must not replace before admission")
                deliverIntent.invoke(next, ignored)
                assertFalse(ignored.hasExtra(MainActivity.EXTRA_COMMAND))
                assertEquals("fixture replacement draft", nextVm.chatState.composerText)
                // Deliberately clear the initial draft; a new command may fill
                // the empty composer immediately but cannot start the runtime.
                nextVm.chatState.composerText = ""
                deliverIntent.invoke(next, Intent())
                val later = Intent(MainActivity.ACTION_EXECUTE_COMMAND)
                    .putExtra(MainActivity.EXTRA_COMMAND, "fixture waiting later command")
                deliverIntent.invoke(next, later)
                assertFalse(later.hasExtra(MainActivity.EXTRA_COMMAND))
                assertEquals("fixture waiting later command", nextVm.chatState.composerText)
                assertFalse(nextVm.uiState.isRunning)
            }
            assertFalse("Cleanup overtook the held worker", cleanedOld.await(300, TimeUnit.MILLISECONDS))
            assertTrue(oldVm.llamaEngine.nativeIsLoaded())
            evidence("retired_activity_blocks_new_owner_while_real_model_held")

            releaseOld.countDown()
            assertTrue("Actual native cleanup did not complete", cleanedOld.await(30, TimeUnit.SECONDS))
            await("Replacement Activity did not acquire owner") {
                onMain { nextVm.hasRuntimeAdmission() && MainActivity.activeInstance === next }
            }
            assertFalse(nextVm.llamaEngine.nativeIsLoaded())
            assertEquals(0L, nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))
            assertFalse(oldVm.hasRuntimeAdmission())
            inst.runOnMainSync {
                assertEquals("fixture waiting later command", nextVm.chatState.composerText)
                assertFalse(nextVm.uiState.isRunning)
                assertNull(nextVm.activeEngine)
                assertFalse(next.intent.hasExtra(MainActivity.EXTRA_COMMAND))
                val later = Intent(MainActivity.ACTION_EXECUTE_COMMAND)
                    .putExtra(MainActivity.EXTRA_COMMAND, "fixture must not replace")
                deliverIntent.invoke(next, later)
                assertFalse(later.hasExtra(MainActivity.EXTRA_COMMAND))
                assertEquals("fixture waiting later command", nextVm.chatState.composerText)
                deliverIntent.invoke(next, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "fixture shared text"))
                assertEquals("fixture waiting later command\n\nfixture shared text", nextVm.chatState.composerText)
                assertFalse(nextVm.uiState.isRunning)
                assertFalse(oldVm.agentModelWork.track(CompletableDeferred<Unit>()))
                assertFalse(old.tryStartFloatingAgentGoal("Open Settings"))
                assertTrue(nextVm.agentModelWork.track(nextLease))
                nextVm.onClearedHookForTest = { cleanedNext.countDown() }
            }
            evidence("actual_gguf_unloaded_before_replacement_admission")
            verifyDrawerLatestQuery(next, nextVm, evidence)

            // The replacement owns a fresh model instance; require genuine JNI load.
            try {
                nextVm.llamaEngine.configuredContextSize = 2048
                nextVm.llamaEngine.configuredKvQuant = KvCacheQuant.FP16
                nextVm.llamaEngine.setModelFile(a, 2)
                nextVm.llamaEngine.loadModelOnCurrentWorker(a, 2).getOrThrow()
                assertTrue(nextVm.llamaEngine.isLoadedFor(a))
                val newGeneration = nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath)
                assertTrue(newGeneration > oldGeneration)
                assertTrue(oldVm.llamaEngine.loadModelOnCurrentWorker(a, 2).isFailure)
                assertEquals(newGeneration, nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))
                evidence("replacement_gguf_loaded_stale_owner_rejected")
            } finally {
                nextLease.complete(Unit)
            }
            inst.runOnMainSync { next.finish() }
            assertTrue("Replacement cleanup did not finish", cleanedNext.await(30, TimeUnit.SECONDS))
            assertFalse(nextVm.llamaEngine.nativeIsLoaded())
            evidence("replacement_final_native_cleanup_verified")
        } finally {
            releaseOld.countDown()
            nextLease.complete(Unit)
            inst.runOnMainSync {
                oldActivity?.let { if (!it.isDestroyed) it.finish() }
                nextActivity?.let { if (!it.isDestroyed) it.finish() }
            }
            worker.shutdown()
            assertTrue("Fixture worker must terminate", worker.awaitTermination(45, TimeUnit.SECONDS))
        }
    }

    // Exercise the real Compose drawer of the already-admitted replacement
    // Activity. Holding its actual worker makes stale publication deterministic.
    private fun verifyDrawerLatestQuery(activity: MainActivity, vm: SilentExecSessionViewModel, evidence: (String) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val packageName = inst.targetContext.packageName
        // This API34 emulator may retain UiAutomation's cached hierarchy after
        // ACTION_SET_TEXT even when the real ViewModel has accepted the edit.
        // Clear only the observation cache, not app state or the actual editor.
        fun clearObservationCache(): Boolean =
            android.os.Build.VERSION.SDK_INT >= 34 && inst.uiAutomation.clearCache()

        fun nodes(fresh: Boolean = true): List<AccessibilityNodeInfo> {
            if (fresh) clearObservationCache()
            val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val found = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node.packageName?.toString() == packageName && node.isVisibleToUser) found.add(node)
                for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
            }
            return found
        }
        // Only fixed synthetic categories/identity labels are exposed. Keep
        // diagnostics useful even when the accessibility hierarchy clips rows.
        fun queryKind(value: CharSequence?): String = when (value?.toString().orEmpty()) {
            "", "Search chats..." -> "empty"
            "alpha-token" -> "alpha"
            "beta-token" -> "beta"
            "removed-token" -> "removed"
            else -> "other"
        }
        fun fixtureIds(items: List<ChatSession>?): String =
            items?.joinToString(",") {
                val id = when (it.id) {
                    "drawer-fixture-a" -> "alpha"
                    "drawer-fixture-b" -> "beta"
                    else -> "other"
                }
                "$id:${queryKind(it.messages.singleOrNull()?.content)}"
            } ?: "pending"
        fun editorNode(fresh: Boolean = true): AccessibilityNodeInfo? {
            val visibleNodes = nodes(fresh)
            // Use the actual drawer's New Chat button geometry; exclude the
            // underlying composer (which may also expose editable semantics).
            val newChat = visibleNodes.firstOrNull {
                it.text?.toString() == "+ New Chat" || it.contentDescription?.toString() == "+ New Chat"
            }?.let { generateSequence(it) { n -> n.parent }.firstOrNull { n -> n.isClickable } }
                ?: return null
            val button = Rect().also(newChat::getBoundsInScreen)
            if (button.isEmpty) return null
            return visibleNodes.filter { node ->
                if (!node.isEditable || !node.isEnabled) false
                else {
                    val b = Rect().also(node::getBoundsInScreen)
                    !b.isEmpty && b.top >= button.bottom &&
                        b.left >= button.left - 4 && b.right <= button.right + 4 &&
                        b.width() >= button.width() / 2
                }
            }.singleOrNull()
        }
        fun editorKind(node: AccessibilityNodeInfo): String {
            if (!node.text.isNullOrEmpty()) return queryKind(node.text)
            // Some Compose versions expose the current token on a content
            // description. Null/placeholder is still an empty editor.
            val described = queryKind(node.contentDescription)
            return if (described in setOf("alpha", "beta")) described else "empty"
        }
        fun inputKind(fresh: Boolean = true): String = editorNode(fresh)?.let(::editorKind) ?: "missing"
        fun stateSummary(): String {
            val result = vm.drawerFilterState.value
            val editor = editorNode()
            val bounds = editor?.let { Rect().also(it::getBoundsInScreen) }
            val labels = nodes()
            fun seen(label: String) = labels.any { it.text?.toString()?.contains(label) == true || it.contentDescription?.toString()?.contains(label) == true }
            return "query=${queryKind(result.query)} field=${editor?.let(::editorKind) ?: "missing"} " +
                "editorBounds=$bounds source=${fixtureIds(result.source)} matches=${fixtureIds(result.matches)} " +
                "alphaVisible=${seen("Fixture Alpha")} betaVisible=${seen("Fixture Beta")}"
        }
        fun phase(value: String) = inst.sendStatus(2, Bundle().apply { putString("drawer_query_phase", value) })
        fun failDrawer(label: String): Nothing {
            // Bounded, synthetic-only hierarchy evidence. Do not log arbitrary
            // page text, chat contents, credentials or model data.
            val fixtureLabels = listOf("Chat History", "Search chats...", "Searching chats…",
                "Fixture Alpha", "Fixture Beta", "alpha-token", "beta-token", "Chat", "Models",
                "Settings", "Permissions", "Permissions Hub", "سجل المحادثات")
            val visibleNodes = nodes()
            val summary = visibleNodes.take(35).joinToString("; ") { node ->
                val bounds = Rect().also(node::getBoundsInScreen)
                val allowed = fixtureLabels.filter {
                    node.text?.toString()?.contains(it) == true ||
                        node.contentDescription?.toString()?.contains(it) == true
                }.joinToString("|")
                "${node.className}[$allowed] click=${node.isClickable} edit=${node.isEditable} " +
                    "enabled=${node.isEnabled} bounds=$bounds"
            }
            val rootPackage = inst.uiAutomation.rootInActiveWindow?.packageName?.toString()
            inst.sendStatus(2, Bundle().apply {
                putString("drawer_failure", "$label; ${stateSummary()}; root=$rootPackage; visible=${visibleNodes.size}; $summary".take(3800))
            })
            throw AssertionError("Drawer fixture: $label (root=$rootPackage, visible=${visibleNodes.size})")
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + if (label == "history control") 12_000 else 8_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            failDrawer(label)
        }
        fun visible(label: String): Boolean = nodes().any {
            it.text?.toString()?.contains(label) == true || it.contentDescription?.toString()?.contains(label) == true
        }
        fun edit(previous: String, value: String, stage: String) {
            val before = queryKind(previous)
            val expected = queryKind(value)
            // A single fresh-node retry is permitted ONLY if neither the
            // actual editor nor the production ViewModel observed the input.
            // Do not mask an accepted edit followed by worker/UI failure.
            for (attempt in 1..2) {
                var editable: AccessibilityNodeInfo? = null
                await("drawer editor before $stage") {
                    editable = editorNode()?.takeIf { editorKind(it) == before }
                    editable != null && queryKind(vm.drawerFilterState.value.query) == before
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }
                val actionReturned = checkNotNull(editable).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                val until = SystemClock.uptimeMillis() + 3_000
                var editorObserved = false
                var queryObserved = false
                var cacheComparisonReported = false
                while (SystemClock.uptimeMillis() < until) {
                    val query = queryKind(vm.drawerFilterState.value.query)
                    var field: String
                    if (query == expected && !cacheComparisonReported) {
                        val cached = inputKind(fresh = false)
                        val cleared = clearObservationCache()
                        field = inputKind(fresh = false)
                        phase("${stage}_accepted_vm_cache_before=${cached}_cleared=${cleared}_after=${field}")
                        cacheComparisonReported = true
                    } else {
                        field = inputKind()
                    }
                    editorObserved = editorObserved || field == expected
                    queryObserved = queryObserved || query == expected
                    if (field == expected && query == expected) {
                        phase("${stage}_input_admitted_attempt=$attempt")
                        return
                    }
                    SystemClock.sleep(50)
                }
                phase("${stage}_attempt=${attempt}_action=${actionReturned}_editorObserved=${editorObserved}_queryObserved=${queryObserved}")
                if (attempt == 1 && !editorObserved && !queryObserved &&
                    inputKind() == before && queryKind(vm.drawerFilterState.value.query) == before) {
                    phase("${stage}_input_not_observed_retry_fresh_node")
                    continue
                }
                // Reuse bounded sanitized diagnostics; the distinct failure
                // label identifies input/VM admission before any row assertion.
                failDrawer("drawer input admission $stage")
            }
            error("Unreachable input admission loop")
        }
        fun tap(node: AccessibilityNodeInfo) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            assertTrue("Drawer control has no visible bounds", !bounds.isEmpty)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try {
                    assertTrue("Drawer touch input was not delivered", inst.uiAutomation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
        }
        val alpha = ChatSession(id = "drawer-fixture-a", title = "Fixture Alpha",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "alpha-token")))
        val beta = ChatSession(id = "drawer-fixture-b", title = "Fixture Beta",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "beta-token")))
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        // Reflection isolates the real queue without adding a production-only
        // test switch or invoking the filter API in place of user input.
        val executor = SilentExecSessionViewModel::class.java.getDeclaredField("drawerFilterExecutor")
            .apply { isAccessible = true }.get(vm) as ExecutorService
        var original = emptyList<ChatSession>()
        try {
            inst.runOnMainSync {
                original = vm.chatState.sessions.toList()
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                vm.chatState.sessions.clear()
                vm.chatState.sessions.addAll(listOf(alpha, beta))
                // The compact IME toolbar intentionally hides the history icon.
                // Establish the same no-keyboard Chat route as the existing history UI test.
                activity.currentFocus?.clearFocus()
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
            inst.waitForIdleSync()
            var menu: AccessibilityNodeInfo? = null
            await("history control") {
                menu = nodes().firstOrNull {
                    it.text?.toString()?.contains("Chat History") == true ||
                        it.contentDescription?.toString()?.contains("Chat History") == true
                }
                menu != null
            }
            // Compose sometimes exposes the label on a non-clickable child of
            // IconButton. Match the established history fixture: tap its bounds.
            tap(checkNotNull(menu))
            await("both unfiltered rows") { visible(alpha.title) && visible(beta.title) }
            evidence("drawer_history_control_opened_actual_rows")
            executor.execute {
                entered.countDown()
                check(release.await(35, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            edit("Search chats...", "alpha-token", "alpha")
            await("nonempty query queued through the actual drawer") {
                val result = vm.drawerFilterState.value
                result.query == "alpha-token" && result.matches == null &&
                    visible("Searching chats…") && !visible(alpha.title) && !visible(beta.title)
            }
            edit("alpha-token", "", "clear")
            await("cleared query immediately restores current rows") {
                val result = vm.drawerFilterState.value
                result.query.isEmpty() && result.matches == listOf(alpha, beta) &&
                    visible(alpha.title) && visible(beta.title)
            }
            release.countDown()
            executor.submit(Runnable {}).get(5, TimeUnit.SECONDS)
            await("stale queued work did not overwrite cleared result") {
                vm.drawerFilterState.value.matches == listOf(alpha, beta) &&
                    visible(alpha.title) && visible(beta.title)
            }
            evidence("drawer_clear_invalidates_real_worker")
            edit("Search chats...", "beta-token", "beta")
            await("body-only query VM publication") {
                val result = vm.drawerFilterState.value
                result.source == listOf(alpha, beta) && result.query == "beta-token" &&
                    result.matches == listOf(beta)
            }
            phase("beta_vm_matches")
            await("body-only query returned beta row") {
                val result = vm.drawerFilterState.value
                result.source == listOf(alpha, beta) && result.query == "beta-token" &&
                    result.matches == listOf(beta) && visible(beta.title) && !visible(alpha.title)
            }
            phase("beta_visible")
            // Keep id/title/timestamp unchanged: the old metadata-keyed UI
            // cached stale body matches for this exact kind of replacement.
            val revisedAlpha = alpha.copy(messages = alpha.messages.map { it.copy(content = "beta-token") })
            val revisedBeta = beta.copy(messages = beta.messages.map { it.copy(content = "removed-token") })
            inst.runOnMainSync {
                vm.chatState.sessions[0] = revisedAlpha
                vm.chatState.sessions[1] = revisedBeta
            }
            await("latest immutable body snapshot VM publication") {
                val result = vm.drawerFilterState.value
                result.source == listOf(revisedAlpha, revisedBeta) && result.query == "beta-token" &&
                    result.matches == listOf(revisedAlpha)
            }
            phase("body_update_vm_matches")
            await("latest immutable body snapshot returned only alpha row") {
                val result = vm.drawerFilterState.value
                result.source == listOf(revisedAlpha, revisedBeta) && result.query == "beta-token" &&
                    result.matches == listOf(revisedAlpha) && visible(alpha.title) && !visible(beta.title)
            }
            phase("body_update_visible")
            evidence("drawer_message_only_snapshot_updates_actual_rows")
        } finally {
            release.countDown()
            inst.runOnMainSync {
                vm.chatState.sessions.clear()
                vm.chatState.sessions.addAll(original)
            }
        }
    }

    /** Real fixture model, no actual Android actions or provider requests. */
    private fun verifyCancellationBeforeNativeEntry(runtime: OnDeviceLlamaEngine, evidence: (String) -> Unit) {
        val worker = Executors.newSingleThreadExecutor()
        val attempts = AtomicInteger()
        val tokens = AtomicInteger()
        val stopped = AtomicBoolean(false)
        val prompt = "Hello, this is a synthetic local inference fixture."
        fun holdNext(entered: CountDownLatch, release: CountDownLatch) {
            runtime.beforeGenerationForTest = {
                attempts.incrementAndGet()
                entered.countDown()
                check(release.await(12, TimeUnit.SECONDS)) { "Native admission fixture barrier timed out" }
            }
        }
        try {
            // A Stop before the engine samples the fresh epoch must still win via the caller predicate.
            stopped.set(true)
            runtime.cancel()
            runtime.beforeGenerationForTest = { attempts.incrementAndGet() }
            assertTrue(runtime.generateChatStreamCancellable(
                prompt, maxTokens = 64, temperature = 0f, onToken = { tokens.incrementAndGet() },
                isCancelled = stopped::get
            ).isFailure)
            assertEquals(0, attempts.get())
            assertEquals(0, tokens.get())
            stopped.set(false)

            // Stop after the final request predicate/native epoch check but before JNI entry.
            val chatEntered = CountDownLatch(1)
            val chatRelease = CountDownLatch(1)
            holdNext(chatEntered, chatRelease)
            try {
                val chat = worker.submit<Result<String>> {
                    runtime.generateChatStreamCancellable(
                        prompt, maxTokens = 64, temperature = 0f, onToken = { tokens.incrementAndGet() },
                        isCancelled = stopped::get
                    )
                }
                assertTrue(chatEntered.await(8, TimeUnit.SECONDS))
                stopped.set(true)
                runtime.cancel()
                assertFalse(chat.isDone)
                chatRelease.countDown()
                assertTrue(chat.get(20, TimeUnit.SECONDS).isFailure)
                assertEquals(1, attempts.get())
                assertEquals(0, tokens.get())
                evidence("chat_pre_jni_stop_no_tokens")
            } finally {
                chatRelease.countDown()
            }

            val agentEntered = CountDownLatch(1)
            val agentRelease = CountDownLatch(1)
            attempts.set(0)
            holdNext(agentEntered, agentRelease)
            val trace = mutableListOf<AgentTraceEvent>()
            val agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    inferenceSource = InferenceSource.OFFLINE
                    executionMode = ExecutionMode.DRY_RUN
                },
                observer = ScreenObserver { ScreenObservation("isolated.fixture", emptyList()) },
                verifiedPerformer = { _, _ -> error("Cancelled fixture must not perform an action") },
                runtimeEngine = LlamaCppRuntime(runtime),
                maxSteps = 1,
                settleDelayMs = 0L
            )
            try {
                val done = worker.submit { agent.run("Inspect the isolated fixture and report its result", { trace.add(it) }) }
                assertTrue(agentEntered.await(8, TimeUnit.SECONDS))
                agent.cancel()
                assertFalse(done.isDone)
                agentRelease.countDown()
                done.get(20, TimeUnit.SECONDS)
                assertEquals(1, attempts.get())
                assertTrue(trace.last() is AgentTraceEvent.Cancelled)
                assertTrue(trace.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
                evidence("agent_pre_jni_stop_no_repair")
            } finally {
                agentRelease.countDown()
            }
            assertTrue(runtime.restoreChatContextAfterAgent())

            // A later owner samples a new epoch; old cancellation is not sticky.
            runtime.beforeGenerationForTest = null
            val fresh = runtime.generateChatStream(
                prompt, maxTokens = 64, temperature = 0f, onToken = {}
            )
            assertTrue("Fresh native generation failed: ${fresh.exceptionOrNull()?.javaClass?.simpleName}", fresh.isSuccess)
            evidence("fresh_generation_after_cancel_succeeded")
        } finally {
            runtime.beforeGenerationForTest = null
            worker.shutdown()
            assertTrue(worker.awaitTermination(20, TimeUnit.SECONDS))
        }
    }

    private fun verifyLateNativePreparation(runtime: OnDeviceLlamaEngine, a: File, b: File) = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bStarted = CountDownLatch(1)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                awaitLocalModelPreparation(worker, timeoutMs = 2_000) {
                    waiting.countDown()
                    // Hold immediately before the real JNI load. This simulates a
                    // preparation that continues even if its caller stops waiting.
                    while (true) {
                        try {
                            check(release.await(12, TimeUnit.SECONDS))
                            break
                        } catch (_: InterruptedException) {
                            // Deliberately continue; the caller timed out, not the worker.
                        }
                    }
                    runtime.setModelFile(a, 2)
                    runtime.loadModelOnCurrentWorker(a, 2).getOrThrow()
                    runtime.isLoadedFor(a)
                }
            }
            assertTrue("First request reached the worker", waiting.await(5, TimeUnit.SECONDS))
            assertEquals("A long load must report timeout, not unavailability", LocalModelPreparation.TIMED_OUT, first.await())
            assertFalse("A must still be unloaded while its preparation is held", runtime.isLoadedFor(a))

            val second = async(start = CoroutineStart.UNDISPATCHED) {
                awaitLocalModelPreparation(worker, timeoutMs = 100_000) {
                    bStarted.countDown()
                    if (!runtime.isLoadedFor(a)) false else {
                        runtime.setModelFile(b, 2)
                        runtime.loadModelOnCurrentWorker(b, 2).getOrThrow()
                        runtime.isLoadedFor(b)
                    }
                }
            }
            assertFalse("B cannot overtake the held preparation", bStarted.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertEquals("B must load after late A completed", LocalModelPreparation.READY, second.await())
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertTrue("Fixture worker must terminate", worker.awaitTermination(45, TimeUnit.SECONDS))
        }
    }
}
