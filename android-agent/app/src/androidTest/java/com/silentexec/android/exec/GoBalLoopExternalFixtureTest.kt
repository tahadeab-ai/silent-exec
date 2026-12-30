package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.danielealbano.androidremotecontrolmcp.services.agent.AgentBrain
import com.danielealbano.androidremotecontrolmcp.services.agent.AgentEvents
import com.danielealbano.androidremotecontrolmcp.services.agent.AgentStep
import com.danielealbano.androidremotecontrolmcp.services.agent.PhoneAgent
import com.danielealbano.androidremotecontrolmcp.services.agent.RunStatus
import com.danielealbano.androidremotecontrolmcp.services.chat.ChatApiResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

/**
 * Real emulator package-manager query, exact Activity launch and strict
 * Accessibility action through the pinned MIT GoBal loop, with a local GGUF
 * choosing list → app → strict screen → actual toggle → done.
 *
 * Opt-in integration seam test, not production UI: the fixture supplies an
 * explicit synthetic-app approval and in-memory action fence. Production
 * Start, actual user consent and durable checkpoint remain separate gates.
 */
class GoBalLoopExternalFixtureTest {
    @Test fun importedGoBalModelLoopUsesRealVerifiedExternalApp() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue("Explicit disposable emulator fixture only", args.getString("goBalAgentFixture") == "true")
        val context = inst.targetContext
        val testPackage = inst.context.packageName
        assertEquals("com.silentexec.android.debug", context.packageName)
        assertNotEquals(context.packageName, testPackage)
        assertTrue(testPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")))
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalMode = settings.executionMode
        val serviceComponent = ComponentName(context, SilentExecAccessibilityService::class.java)
        val a11y = checkNotNull(context.getSystemService(AccessibilityManager::class.java))
        val runtime = OnDeviceLlamaEngine(context)
        var activity: MainActivity? = null
        var serviceModified = false
        val cancelled = AtomicBoolean(false)
        val goal = "In Moonlight Desk, enable focus mode."
        val model = File(context.filesDir, "ci-qwen-chat-continuity.gguf").canonicalFile
        assertEquals(context.filesDir.canonicalFile, model.parentFile)
        val expectedHash = args.getString("genericAgentModelSha256").orEmpty()
        fun shell(command: String): String = auto.executeShellCommand(command).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        assertTrue("Only an isolated clean emulator may run this fixture", originalServices in listOf("", "null"))
        val originalEnabled = shell("settings get secure accessibility_enabled")
        assertTrue(originalEnabled in listOf("", "null", "0", "1"))
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("gobal_agent_fixture", value) })
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun activePackage() = auto.rootInActiveWindow?.packageName?.toString()
        fun focusedHost(): Boolean {
            var result = false
            inst.runOnMainSync { result = activity?.hasWindowFocus() == true }
            return result
        }
        fun readToggle(label: String): Boolean? {
            val root = auto.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != testPackage) return null
            return root.findAccessibilityNodeInfosByText(label).filter {
                it.isVisibleToUser && it.isCheckable && it.packageName?.toString() == testPackage && it.text?.toString() == label
            }.singleOrNull()?.isChecked
        }

        try {
            // Pin actual staged bytes; no downloader or provider credentials in this test.
            assertEquals("aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", expectedHash)
            assertTrue("Pinned GGUF fixture missing", model.isFile)
            assertEquals(1_280_835_840L, model.length())
            val digest = MessageDigest.getInstance("SHA-256")
            model.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals(expectedHash, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            val host = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = host
            serviceModified = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(serviceComponent.flattenToString(), shell("settings get secure enabled_accessibility_services"))
            await("Disposable test service did not bind", 30_000) {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                    val info = it.resolveInfo?.serviceInfo ?: return@any false
                    ComponentName(info.packageName, info.name) == serviceComponent
                } && SilentExecAccessibilityService.get() != null
            }
            inst.runOnMainSync {
                val vm = ViewModelProvider(host)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            await("Actual host window is not ready") {
                activePackage() == context.packageName && focusedHost() &&
                    SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName == context.packageName
            }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            assertTrue("Strict external collector must reject own host",
                service.observeStrictGenericPlanning(goal) is StrictGenericPlanningResult.Unavailable)
            mark("host_self_tree_rejected")

            val expected = LocalLauncherIdentity(testPackage, GenericBootstrapTargetActivity::class.java.name)
            val tools = GoBalProofTools(context, expected, goal, service, cancelled, ::focusedHost, ::mark)
            // Preserve the real test's exact local model bytes. No live API.
            runtime.strictGbnfGrammar = false
            assertTrue("Actual native local model failed to load", runtime.loadModel(model, threads = 2, nCtx = 4096))
            mark("pinned_local_model_loaded")
            var turns = 0
            val brain = AgentBrain { messages ->
                if (cancelled.get() || ++turns > 16 || messages.any { it.images.isNotEmpty() }) {
                    mark("brain_stop cancelled=${cancelled.get()} turns=$turns images=${messages.any { it.images.isNotEmpty() }}")
                    ChatApiResult(ok = false, error = "Bounded fixture stopped")
                } else {
                    val job = currentCoroutineContext()[Job]
                    val system = messages.firstOrNull { it.role == "system" }?.text.orEmpty() +
                        "\nOriginal goal (must remain in scope): $goal"
                    val user = messages.lastOrNull()?.takeIf { it.role == "user" }?.text.orEmpty()
                    val history = messages.drop(1).dropLast(1).map { it.role to it.text }
                    val prompt = PromptFormatter.buildMultiTurnChatMLPrompt(system, history, user,
                        enableThinking = false, contextLimitTokens = 4096, reserveOutputTokens = 320)
                    mark("brain_turn=$turns prompt_chars=${prompt.length} message_count=${messages.size}")
                    if (prompt.length > 7500) {
                        mark("brain_turn=$turns rejected=prompt_budget")
                        ChatApiResult(ok = false, error = "Local prompt budget exceeded")
                    }
                    else withContext(Dispatchers.Default) {
                        tools.recordModelVisibleRows(prompt)
                        val generated = runtime.generateChatStreamCancellable(prompt, maxTokens = 320,
                            temperature = 0.0f, onToken = {}, isCancelled = { cancelled.get() || job?.isActive == false })
                        val raw = generated.getOrNull()
                        if (raw == null) {
                            mark("brain_turn=$turns rejected=generation_failed")
                            ChatApiResult(ok = false, error = "Local model generation failed")
                        }
                        else {
                            val clean = PromptFormatter.stripThinkBlocks(raw).cleanContent.trim()
                                .removeSuffix("<|im_end|>").trim()
                            // Exact one JSON object, no tool calls hidden after
                            // prose or a second object. Upstream parser then
                            // interprets its own AgentMove protocol.
                            val obj = runCatching { Json.parseToJsonElement(clean) as? JsonObject }.getOrNull()
                            if (obj == null || clean.length > 4000) {
                                mark("brain_turn=$turns rejected=invalid_json raw_chars=${raw.length} clean_chars=${clean.length}")
                                ChatApiResult(ok = false, error = "Expected exactly one JSON object")
                            } else {
                                // Only a fixed vocabulary; never emit model text, arguments or screen contents.
                                val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                val category = if (action in setOf("plan", "note", "explore", "close", "goto", "done", "fail",
                                        "hand_over", "list_apps", "open_app", "get_screen_state", "click_node")) action else "other"
                                mark("brain_turn=$turns action=$category raw_chars=${raw.length} clean_chars=${clean.length}")
                                ChatApiResult(ok = true, content = obj.toString())
                            }
                        }
                    }
                }
            }
            val events = object : AgentEvents {
                override fun step(step: AgentStep) { mark("agent_step_ok=${step.ok}") }
                override fun waitingForApproval(waiting: Boolean) { mark("fixture_waiting_approval=$waiting") }
                override fun archived(skillName: String) { error("Recording/replay must be disabled") }
                override fun takeNotes(): List<String> = emptyList()
            }
            val result = runBlocking {
                withTimeout(300_000L) {
                    PhoneAgent(tools = tools, brain = brain, gate = tools, events = events, planFirst = true).run(goal)
                }
            }
            mark("outcome=${result.status.name} turns=$turns approvals=${tools.explicitFixtureApprovals} verified_actions=${tools.verifiedActions} initial_unchecked=${tools.initialFocusUnchecked} final_evidence=${tools.finalCheckedEvidenceSeenByModel}")
            assertEquals("Model did not finish the whole arbitrary fixture goal", RunStatus.DONE, result.status)
            assertTrue("Loop must involve multiple real model calls", turns >= 3)
            assertEquals(1, tools.explicitFixtureApprovals)
            assertEquals(1, tools.verifiedActions)
            assertTrue("Initial unchecked state not observed", tools.initialFocusUnchecked)
            assertTrue("Model did not receive final checked state", tools.finalCheckedEvidenceSeenByModel)
            assertEquals(testPackage, activePackage())
            assertEquals(true, readToggle("Focus mode"))
            assertEquals(false, readToggle("Compact view"))
            mark("imported_gobal_model_loop_real_external_toggle_verified")
        } finally {
            cancelled.set(true)
            runtime.unload()
            shell("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
            activity?.let { owner -> inst.runOnMainSync { owner.finish() } }
            settings.inferenceSource = originalSource
            settings.executionMode = originalMode
            if (serviceModified) {
                shell("settings delete secure enabled_accessibility_services")
                if (originalEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled")
                else shell("settings put secure accessibility_enabled $originalEnabled")
            }
        }
    }
}
