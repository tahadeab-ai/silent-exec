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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test


/** Test-only bounded native JSON contract for the imported AgentProtocol. */
private object GoBalFixtureGrammar {
    const val MAX_OUTPUT_TOKENS = 320
    const val CONTEXT = 4096
    // Qwen's pinned byte-level BPE has at most one token per input byte,
    // plus special/BOS framing. JNI GetStringUTFChars uses modified UTF-8.
    // Reserve full output and additional headroom before legacy splice.
    const val MAX_PROMPT_BYTES = CONTEXT - MAX_OUTPUT_TOKENS - 64

    // No opening-brace prefill: native grammar sampler starts at root and
    // the native JSON completion scanner observes the generated opening brace.
    // All four admitted tools and the safe protocol-level plan/terminal/map
    // moves remain model-selected. No skill replay or hidden alternate action.
    val grammar = """
root ::= "{" ws "\"thought\"" colon str comma "\"at\"" colon str comma "\"step\"" colon step comma "\"outcome\"" colon str comma "\"action\"" colon move ws "}"
move ::= "\"plan\"" args plan | "\"list_apps\"" args empty | "\"open_app\"" args launch | "\"get_screen_state\"" args empty | "\"click_node\"" args click | "\"done\"" args done | "\"fail\"" args reason | "\"hand_over\"" args reason | "\"note\"" args note | "\"explore\"" args explore | "\"close\"" args close
args ::= comma "\"args\"" colon
step ::= [0-7]
plan ::= "{" ws "\"steps\"" colon str-list ws "}"
str-list ::= "[" ws str (comma str){0,6} ws "]"
empty ::= "{" ws "}"
launch ::= "{" ws "\"package_id\"" colon str (comma "\"fresh\"" colon bool)? ws "}"
click ::= "{" ws "\"node_id\"" colon str ws "}"
done ::= "{" ws "\"ok\"" colon bool comma "\"summary\"" colon str ws "}"
reason ::= "{" ws "\"reason\"" colon str ws "}"
note ::= "{" ws (note-text (comma note-about)? (comma note-items)? | note-about (comma note-items)? | note-items)? ws "}"
note-text ::= "\"text\"" colon str
note-about ::= "\"about\"" colon str
note-items ::= "\"items\"" colon "{" ws (str colon str (comma str colon str){0,6})? ws "}"
explore ::= "{" ws "\"under\"" colon str comma "\"names\"" colon str-list ws "}"
close ::= "{" ws "\"at\"" colon str comma "\"reason\"" colon str ws "}"
bool ::= "true" | "false"
colon ::= ws ":" ws
comma ::= ws "," ws
str ::= "\"" char* "\""
char ::= [^"\\\x00-\x1f<>] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4})
ws ::= [ \t\n\r]?
""".trimIndent()

    // Independent exact shape check on native output. No fallback parsing,
    // repair, model text logging or synthetically selecting an action.
    fun parse(raw: String): JsonObject? {
        val clean = raw.trim()
        if (clean.length > 4000) return null
        val obj = runCatching { Json.parseToJsonElement(clean) as? JsonObject }.getOrNull() ?: return null
        if (obj.keys != setOf("thought", "at", "step", "outcome", "action", "args")) return null
        fun text(value: kotlinx.serialization.json.JsonElement?): String? =
            (value as? JsonPrimitive)?.takeIf { it.isString && "<|" !in it.content && "|>" !in it.content }?.content
        if (listOf("thought", "at", "outcome").any { text(obj[it]) == null }) return null
        val step = (obj["step"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
        if (step !in 0..7) return null
        val action = text(obj["action"]) ?: return null
        val args = obj["args"] as? JsonObject ?: return null
        fun hasStrings(vararg keys: String) =
            args.keys == keys.toSet() && keys.all { text(args[it]) != null }
        fun stringList(key: String): Boolean {
            val list = args[key] as? JsonArray ?: return false
            return list.size in 1..7 && list.all { !text(it).isNullOrBlank() }
        }
        fun bool(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != null
        val valid = when (action) {
            "plan" -> args.keys == setOf("steps") && stringList("steps")
            "list_apps", "get_screen_state" -> step in 1..7 && args.isEmpty()
            "open_app" -> step in 1..7 && args.keys in listOf(setOf("package_id"), setOf("package_id", "fresh")) &&
                !text(args["package_id"]).isNullOrBlank() && (!args.containsKey("fresh") || bool("fresh"))
            "click_node" -> step in 1..7 && args.keys == setOf("node_id") && !text(args["node_id"]).isNullOrBlank()
            "done" -> args.keys == setOf("ok", "summary") && bool("ok") && text(args["summary"]) != null
            "fail", "hand_over" -> hasStrings("reason")
            "note" -> args.keys.all { it in setOf("text", "about", "items") } &&
                listOf("text", "about").all { !args.containsKey(it) || text(args[it]) != null } &&
                (!args.containsKey("items") || (args["items"] as? JsonObject)?.let { items ->
                    items.size <= 7 && items.all { (key, value) -> "<|" !in key && "|>" !in key && text(value) != null }
                } == true)
            "explore" -> args.keys == setOf("under", "names") && text(args["under"]) != null && stringList("names")
            "close" -> hasStrings("at", "reason")
            else -> false
        }
        return obj.takeIf { valid }
    }

    fun modifiedUtf8Bytes(value: String): Int = value.fold(0) { total, ch ->
        total + when {
            ch.code in 1..0x7f -> 1
            ch.code <= 0x7ff -> 2
            else -> 3
        }
    }

    // The initial user message is also preserved as the pinned original goal
    // in system. Historical user+assistant exchanges may be removed whole.
    // Never shorten latest user/tool response or system; fail closed if they
    // themselves exceed budget. Record only the exact admitted resulting prompt.
    fun prompt(system: String, history: List<Pair<String, String>>, user: String): String? {
        var kept = history
        while (true) {
            val result = PromptFormatter.buildMultiTurnChatMLPrompt(system, kept, user,
                enableThinking = false, contextLimitTokens = CONTEXT, reserveOutputTokens = MAX_OUTPUT_TOKENS)
            if (result.length <= 7500 && modifiedUtf8Bytes(result) <= MAX_PROMPT_BYTES) return result
            if (kept.isEmpty()) return null
            // GoBal history alternates user/assistant, ends in assistant.
            if (kept.size < 2 || kept[0].first != "user" || kept[1].first != "assistant") return null
            kept = kept.drop(2)
        }
    }
}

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

    private fun strictGoBalJsonContractAndPromptBound() {
        fun move(action: String, args: String, step: Int = 1) =
            """{"thought":"","at":"","step":$step,"outcome":"","action":"$action","args":$args}"""
        val accepted = listOf(
            move("plan", """{"steps":["One","Two"]}""", 0),
            move("list_apps", "{}"),
            move("open_app", """{"package_id":"example.app"}"""),
            move("get_screen_state", "{}"),
            move("click_node", """{"node_id":"g1n2"}"""),
            move("done", """{"ok":true,"summary":"Verified"}"""),
            move("fail", """{"reason":"Unavailable"}""", 0),
            move("hand_over", """{"reason":"User approval needed"}""", 0)
        )
        assertTrue(accepted.all { GoBalFixtureGrammar.parse(it) != null })
        val rejected = listOf(
            move("plan", """{"steps":[]}""", 0),
            move("click_node", """{"node_id":"g1n2","extra":"x"}"""),
            move("click_node", """{"node_id":"g1n2"}""", 0),
            move("click_node", """{"node_id":2}"""),
            move("open_app", """{"package_id":"example.app","fresh":"true"}"""),
            move("done", """{"ok":"true","summary":"No"}"""),
            move("send_message", "{}"),
            accepted.first() + accepted.last(),
            "<think>untrusted</think>" + accepted.first()
        )
        assertTrue(rejected.all { GoBalFixtureGrammar.parse(it) == null })
        val system = "Pinned instructions"
        val latest = "latest offered row"
        val prompt = checkNotNull(GoBalFixtureGrammar.prompt(system,
            listOf("user" to "x".repeat(5000), "assistant" to "old response"), latest))
        assertTrue(system in prompt && latest in prompt && "old response" !in prompt)
        assertTrue(GoBalFixtureGrammar.modifiedUtf8Bytes(prompt) <= GoBalFixtureGrammar.MAX_PROMPT_BYTES)
        assertTrue(!prompt.trimEnd().endsWith("{"))
        assertNull(GoBalFixtureGrammar.prompt(system, emptyList(), "x".repeat(5000)))
        assertEquals(11, GoBalFixtureGrammar.modifiedUtf8Bytes("a\u0000\u0627\uD83D\uDE00"))
    }

    @Test fun importedGoBalModelLoopUsesRealVerifiedExternalApp() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue("Explicit disposable emulator fixture only", args.getString("goBalAgentFixture") == "true")
        strictGoBalJsonContractAndPromptBound()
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
            runtime.strictGbnfGrammar = true
            assertTrue("Actual native local model failed to load", runtime.loadModel(model, threads = 2, nCtx = 4096))
            assertEquals(GoBalFixtureGrammar.CONTEXT, runtime.nativeGetActiveCtx())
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
                    val prompt = GoBalFixtureGrammar.prompt(system, history, user)
                    if (prompt == null || runtime.nativeGetActiveCtx() != GoBalFixtureGrammar.CONTEXT) {
                        mark("brain_turn=$turns rejected=prompt_budget")
                        ChatApiResult(ok = false, error = "Local prompt budget exceeded")
                    } else withContext(Dispatchers.Default) {
                        mark("brain_turn=$turns prompt_chars=${prompt.length} message_count=${messages.size} prompt_bytes=${GoBalFixtureGrammar.modifiedUtf8Bytes(prompt)} grammar=true")
                        tools.recordModelVisibleRows(prompt)
                        val generated = runtime.inferPlanOrActionJsonCancellable(
                            userQuery = prompt, grammarText = GoBalFixtureGrammar.grammar,
                            maxTokens = GoBalFixtureGrammar.MAX_OUTPUT_TOKENS,
                            isCancelled = { cancelled.get() || job?.isActive == false }
                        )
                        val raw = generated.getOrNull()
                        if (raw == null) {
                            mark("brain_turn=$turns rejected=generation_failed")
                            ChatApiResult(ok = false, error = "Local model generation failed")
                        } else {
                            val obj = GoBalFixtureGrammar.parse(raw)
                            if (obj == null) {
                                mark("brain_turn=$turns rejected=invalid_json raw_chars=${raw.length} clean_chars=${raw.trim().length}")
                                ChatApiResult(ok = false, error = "Expected exactly one protocol JSON object")
                            } else {
                                // The exact validated native output, not repaired or reconstructed.
                                val category = (obj["action"] as JsonPrimitive).content
                                mark("brain_turn=$turns action=$category raw_chars=${raw.length} clean_chars=${raw.trim().length}")
                                ChatApiResult(ok = true, content = raw.trim())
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
