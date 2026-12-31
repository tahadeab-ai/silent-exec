package com.silentexec.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ModelsSection
import com.silentexec.android.ui.ProviderFeedbackKind
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Actual installed debug app and actual localhost HTTP. No real provider, key or user data. */
class ProviderActivationUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun discoveryAndTestDoNotActivateUnavailableModelThenValidChatActivates() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerAcceptance") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(
            AppSettings.KEY_PROVIDER_PRESET, AppSettings.KEY_OPENAI_API_BASE,
            AppSettings.KEY_OPENAI_API_MODEL, AppSettings.KEY_OPENAI_API_KEY,
            AppSettings.KEY_INFERENCE_SOURCE, AppSettings.KEY_ONBOARDING_READINESS_SHOWN,
            AppSettings.KEY_ACTIVE_MODEL_FILE, AppSettings.KEY_CLOUD_VERIFIED_PRESET,
            AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, AppSettings.KEY_MAX_OUTPUT_TOKENS
        )
        val saved = keys.associateWith { prefs.all[it] }
        val automation = inst.uiAutomation
        val oldAccessibilityFlags = automation.serviceInfo.flags
        val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val modelIds = (1..35).map { String.format(Locale.ROOT, "fixture-%02d", it) }
        check(modelIds.first() == "fixture-01" && modelIds.last() == "fixture-35")
        val discovered = """{"data":[${modelIds.joinToString(",") { """{"id":"$it"}""" }}]}"""
        val acceptedRequests = AtomicInteger()
        val completedRequests = AtomicInteger()
        // One existing localhost response is held until its real pending UI
        // detail has been inspected. No extra request, sleep, or fake result.
        val allowUnavailableResponse = CountDownLatch(1)
        val exchange = FutureTask(Callable {
            socket.soTimeout = 90_000
            val requests = mutableListOf<String>()
            repeat(3) { step ->
                socket.accept().use { connection ->
                    acceptedRequests.incrementAndGet()
                    connection.soTimeout = 5000
                    val input = DataInputStream(connection.getInputStream().buffered())
                    @Suppress("DEPRECATION")
                    fun line() = input.readLine() ?: error("Unexpected HTTP EOF")
                    val first = line()
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        check(headers.size < 128 && header.length <= 8192)
                        val colon = header.indexOf(':')
                        check(colon > 0)
                        val name = header.substring(0, colon).lowercase(Locale.ROOT)
                        check(name != "authorization")
                        check(headers.put(name, header.substring(colon + 1).trim()) == null)
                    }
                    val body = input.readFixtureBody(headers).toString(Charsets.UTF_8)
                    requests.add("$first\n$body")
                    val (status, mime, response) = when (step) {
                        0 -> {
                            check(first.startsWith("GET /v1/models "))
                            Triple("200 OK", "application/json", discovered)
                        }
                        1 -> {
                            check(first.startsWith("POST /v1/chat/completions "))
                            check(org.json.JSONObject(body).getString("model") == "fixture-35")
                            check(org.json.JSONObject(body).getBoolean("stream"))
                            check(org.json.JSONObject(body).getInt("max_tokens") == 4096)
                            Triple("404 Not Found", "application/json", """{"error":{"message":"fixture-private-error"}}""")
                        }
                        else -> {
                            check(first.startsWith("POST /v1/chat/completions "))
                            check(org.json.JSONObject(body).getString("model") == "fixture-01")
                            check(org.json.JSONObject(body).getBoolean("stream"))
                            check(org.json.JSONObject(body).getInt("max_tokens") == 4096)
                            Triple("200 OK", "text/event-stream",
                                "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    if (step == 1) check(allowUnavailableResponse.await(20, TimeUnit.SECONDS)) {
                        "Pending provider feedback was not observed before the bounded fixture response"
                    }
                    val payload = response.toByteArray(Charsets.UTF_8)
                    connection.getOutputStream().apply {
                        write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\n" +
                            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        write(payload)
                        flush()
                    }
                    completedRequests.incrementAndGet()
                }
            }
            requests.size
        })
        Thread(exchange, "provider-activation-test-fixture").apply { isDaemon = true; start() }
        var activity: MainActivity? = null
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            // Synthetic legacy config has no previously verified receipt.
            assertTrue(prefs.edit().remove(AppSettings.KEY_CLOUD_VERIFIED_PRESET).remove(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT).commit())
            settings.openAiApiBase = "https://fixture.invalid/v1"
            settings.openAiApiModel = "legacy-unverified-fixture"
            settings.openAiApiKey = ""
            settings.providerPreset = "LOCAL_GGUF"
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = ""
            settings.onboardingReadinessShown = true
            assertTrue(prefs.edit().putInt(AppSettings.KEY_MAX_OUTPUT_TOKENS, 4096).commit())
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = launched
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.showPermissionsHub = false
                vm.uiState.isArabic = false
            }
            fun control(tag: String) = compose.onNodeWithTag(tag).let { node ->
                if (tag == "provider_test" || tag == "provider_activate" || tag == "provider_submit_footer") node
                else node.performScrollTo()
            }
            fun modelsSection(name: String) {
                if (compose.onAllNodes(androidx.compose.ui.test.hasTestTag("models_section_picker"))
                        .fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithTag("models_section_picker").assertIsDisplayed().assertIsEnabled()
                        .assertHasClickAction().performTouchInput { click() }
                }
                compose.onNodeWithTag("models_section_$name").assertIsDisplayed().assertIsEnabled()
                    .assertHasClickAction().performTouchInput { click() }
            }
            fun phase(value: String) {
                inst.sendStatus(2, Bundle().apply { putString("provider_fixture_phase", value) })
            }
            data class EditIme(val known: Boolean, val visible: Boolean, val bottom: Int, val focused: Boolean)
            fun editIme(): EditIme {
                lateinit var sample: EditIme
                inst.runOnMainSync {
                    assertTrue("Provider editor lost its owning activity",
                        MainActivity.activeInstance === launched && !launched.isDestroyed)
                    assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
                    val insets = ViewCompat.getRootWindowInsets(launched.window.decorView)
                    val type = WindowInsetsCompat.Type.ime()
                    sample = EditIme(insets != null, insets?.isVisible(type) == true,
                        insets?.getInsets(type)?.bottom ?: 0, launched.hasWindowFocus())
                }
                return sample
            }
            fun focusProviderModelForSubmit(marker: String) {
                // Closing the searchable model dialog transfers IME ownership
                // back to the activity asynchronously. A first visible inset
                // can still describe the closing dialog's keyboard. Observe
                // the closed dialog and stable owner before one real editor tap.
                val field = control("provider_model_id")
                fun modelFieldSample(): Pair<Int, EditIme>? {
                    compose.waitForIdle()
                    if (compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_search"))
                            .fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_test_status"))
                            .fetchSemanticsNodes().isNotEmpty()) return null
                    val before = editIme()
                    val editors = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_id"))
                        .fetchSemanticsNodes()
                    val editor = editors.singleOrNull() ?: return null
                    val after = editIme()
                    if (before != after || !after.known || !after.focused ||
                        (after.visible && after.bottom <= 0) || (!after.visible && after.bottom != 0)) return null
                    return editor.id to after
                }
                fun awaitStableEditor(requireIme: Boolean, phaseName: String) {
                    val deadline = SystemClock.uptimeMillis() + 8_000
                    var last: Pair<Int, EditIme>? = null
                    var since = 0L
                    var samples = 0
                    var verified = false
                    var observed = EditIme(false, false, 0, false)
                    try {
                        while (!verified && SystemClock.uptimeMillis() < deadline) {
                            val current = modelFieldSample()?.takeIf { pin ->
                                !requireIme || (pin.second.visible && pin.second.bottom > 0 &&
                                    compose.onNodeWithTag("provider_model_id").fetchSemanticsNode()
                                        .config.getOrNull(SemanticsProperties.Focused) == true)
                            }
                            observed = editIme()
                            val now = SystemClock.uptimeMillis()
                            if (current == null || current != last) {
                                last = current
                                since = now
                                samples = if (current == null) 0 else 1
                            } else samples++
                            if (current != null && samples >= 4 && now - since >= 400 &&
                                SystemClock.uptimeMillis() < deadline) {
                                val finalSample = modelFieldSample()
                                verified = finalSample == current && (!requireIme ||
                                    compose.onNodeWithTag("provider_model_id").fetchSemanticsNode()
                                        .config.getOrNull(SemanticsProperties.Focused) == true) &&
                                    SystemClock.uptimeMillis() < deadline
                            }
                            if (!verified) SystemClock.sleep(100)
                        }
                    } finally {
                        inst.sendStatus(2, Bundle().apply {
                            putString("provider_fixture_editor_phase", phaseName)
                            putString("provider_fixture_editor_ime", "verified=$verified,known=${observed.known}," +
                                "visible=${observed.visible},bottom=${observed.bottom},owner_focused=${observed.focused}")
                        })
                    }
                    check(verified) { "Stable provider editor observation failed: $phaseName" }
                }
                awaitStableEditor(requireIme = false, phaseName = "before_editor_touch")
                val target = field.assertIsDisplayed()
                assertEquals(target.getUnclippedBoundsInRoot(), target.getBoundsInRoot())
                target.performTouchInput { click() }
                awaitStableEditor(requireIme = true, phaseName = "after_editor_touch")
                phase(marker)
            }
            data class SubmitState(
                val accepted: Int, val completed: Int, val testing: Boolean, val message: Boolean,
                val canActivate: Boolean, val cloudActive: Boolean, val verified: Boolean,
                val draft: Long, val discovery: Long, val exchangeDone: Boolean
            )
            fun submitState(): SubmitState {
                lateinit var sample: SubmitState
                inst.runOnMainSync {
                    assertTrue("Provider submit lost its owning activity",
                        MainActivity.activeInstance === launched && !launched.isDestroyed)
                    assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
                    sample = SubmitState(acceptedRequests.get(), completedRequests.get(),
                        vm.uiState.isTestingConnection, vm.uiState.connectionTestMessage != null,
                        vm.uiState.canActivateProvider, settings.inferenceSource == InferenceSource.OPENAI_COMPAT,
                        settings.hasVerifiedCloudConfig(), vm.uiState.providerDraftRevision,
                        vm.uiState.providerDiscoveryRevision, exchange.isDone)
                }
                return sample
            }
            fun reportSubmitState(tag: String, phaseName: String, baseline: SubmitState, actual: SubmitState) {
                // Only fixture-owned booleans/counts/revision deltas. Never
                // print a model ID, field value, receipt, prompt or raw response.
                inst.sendStatus(2, Bundle().apply {
                    putString("provider_fixture_submit_tag", tag)
                    putString("provider_fixture_submit_state_phase", phaseName)
                    putString("provider_fixture_submit_state",
                        "accepted=${actual.accepted},completed=${actual.completed}," +
                            "accepted_delta=${actual.accepted - baseline.accepted}," +
                            "completed_delta=${actual.completed - baseline.completed}," +
                            "testing=${actual.testing},message_present=${actual.message}," +
                            "can_activate=${actual.canActivate},cloud_active=${actual.cloudActive}," +
                            "verified=${actual.verified},draft_delta=${actual.draft - baseline.draft}," +
                            "discovery_delta=${actual.discovery - baseline.discovery},exchange_done=${actual.exchangeDone}")
                })
            }
            data class SubmitWindow(val visible: Rect, val originX: Int, val originY: Int, val imeBottom: Int,
                val windowArea: Rect, val gestureLeft: Int, val gestureTop: Int,
                val gestureRight: Int, val gestureBottom: Int)
            fun submitWindow(): SubmitWindow? {
                var sample: SubmitWindow? = null
                inst.runOnMainSync {
                    assertTrue("Provider submit lost its owning activity",
                        MainActivity.activeInstance === launched && !launched.isDestroyed)
                    assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
                    val decor = launched.window.decorView
                    val insets = ViewCompat.getRootWindowInsets(decor)
                    val type = WindowInsetsCompat.Type.ime()
                    val bottom = insets?.getInsets(type)?.bottom ?: 0
                    if (decor.isAttachedToWindow && launched.hasWindowFocus() &&
                        insets?.isVisible(type) == true && bottom > 0 &&
                        android.os.Build.VERSION.SDK_INT >= 30) {
                        val windowArea = Rect(launched.windowManager.currentWindowMetrics.bounds)
                        val area = Rect(windowArea)
                        val gestures = checkNotNull(insets).getInsets(WindowInsetsCompat.Type.systemGestures())
                        val visible = Rect().also { decor.getWindowVisibleDisplayFrame(it) }
                        val screen = IntArray(2).also { decor.getLocationOnScreen(it) }
                        val window = IntArray(2).also { decor.getLocationInWindow(it) }
                        // Intersect the real visible frame with the window area
                        // above the observed IME. Coordinates are screen pixels.
                        area.bottom -= bottom
                        if (!area.isEmpty && visible.intersect(area) && !visible.isEmpty) {
                            sample = SubmitWindow(visible, screen[0] - window[0],
                                screen[1] - window[1], bottom, windowArea, gestures.left, gestures.top, gestures.right, gestures.bottom)
                        }
                    }
                }
                return sample
            }
            fun treeRootNode(node: SemanticsNode): SemanticsNode? {
                var current = node
                repeat(64) {
                    val parent = current.parent ?: return if (current.isRoot) current else null
                    current = parent
                }
                return null
            }
            fun treeRootId(node: SemanticsNode): Int? = treeRootNode(node)?.id
            data class SubmitPin(
                val nodeId: Int, val rootId: Int, val footerId: Int, val formId: Int,
                val target: Rect, val footer: Rect, val form: Rect, val window: SubmitWindow
            )
            data class SubmitIdentity(
                val draftPreset: String, val draftBase: String, val draftModel: String, val draftKey: String,
                val savedPreset: String, val savedBase: String, val savedModel: String, val receipt: String?
            )
            fun submitIdentity(): SubmitIdentity {
                lateinit var identity: SubmitIdentity
                inst.runOnMainSync {
                    assertTrue("Provider identity observation lost owner",
                        MainActivity.activeInstance === launched && !launched.isDestroyed)
                    assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
                    identity = SubmitIdentity(vm.uiState.selectedPresetId, vm.uiState.apiBaseUrl,
                        vm.uiState.apiModel, vm.uiState.apiKey, settings.providerPreset, settings.openAiApiBase,
                        settings.openAiApiModel, prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
                }
                return identity
            }
            fun clickProviderSubmitWithVisibleIme(tag: String, expectedPriorRequests: Int): SubmitState {
                // The production footer is separate from the scrollable form.
                // No scrolling, callback shortcut, Back or retry can make an
                // otherwise clipped footer pass this actual geometry proof.
                val beforeScroll = submitState()
                val identityBeforeScroll = submitIdentity()
                assertTrue("Synthetic provider draft not exact before positioning",
                    identityBeforeScroll.draftPreset == "OLLAMA" &&
                        identityBeforeScroll.draftBase == "http://127.0.0.1:${socket.localPort}/v1" &&
                        identityBeforeScroll.draftModel == (if (expectedPriorRequests == 1) "fixture-35" else "fixture-01"))
                assertTrue("Synthetic provider key must be empty", identityBeforeScroll.draftKey.isEmpty())
                fun assertSamePositioningState() {
                    val current = submitState()
                    assertTrue("Provider identity changed during positioning", submitIdentity() == identityBeforeScroll)
                    assertTrue("Provider state or counters changed during positioning",
                        current.accepted == beforeScroll.accepted && current.completed == beforeScroll.completed &&
                            current.testing == beforeScroll.testing && current.message == beforeScroll.message &&
                            current.canActivate == beforeScroll.canActivate && current.cloudActive == beforeScroll.cloudActive &&
                            current.verified == beforeScroll.verified && current.draft == beforeScroll.draft &&
                            current.discovery == beforeScroll.discovery)
                }
                reportSubmitState(tag, "before_footer_observation", beforeScroll, beforeScroll)
                val reasons = linkedMapOf<String, Int>()
                var geometry = "not_observed"
                fun reject(reason: String): SubmitPin? {
                    reasons[reason] = (reasons[reason] ?: 0) + 1
                    return null
                }
                fun reportGeometry() {
                    inst.sendStatus(2, Bundle().apply {
                        putString("provider_fixture_submit_tag", tag)
                        putString("provider_fixture_submit_geometry", geometry)
                        putString("provider_fixture_submit_geometry_reasons",
                            reasons.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none=0" })
                    })
                }
                fun pin(): SubmitPin? {
                    check(compose.mainClock.autoAdvance)
                    compose.waitForIdle()
                    val before = submitWindow() ?: run {
                        val ime = editIme()
                        return reject(when {
                            !ime.known -> "owner_insets_unknown"
                            !ime.focused -> "owner_window_focus_lost"
                            !ime.visible -> "owner_ime_hidden"
                            ime.bottom <= 0 -> "owner_ime_bottom_zero"
                            else -> "owner_visible_frame_invalid"
                        })
                    }
                    val targets = compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes()
                    val node = targets.singleOrNull() ?: return reject("submit_absent_or_duplicate")
                    val editors = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_id")).fetchSemanticsNodes()
                    val editor = editors.singleOrNull() ?: return reject("editor_absent_or_duplicate")
                    if (editor.config.getOrNull(SemanticsProperties.Focused) != true)
                        return reject("editor_not_focused")
                    val footers = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_submit_footer")).fetchSemanticsNodes()
                    val footer = footers.singleOrNull() ?: return reject("footer_absent_or_duplicate")
                    val forms = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("models_screen_list")).fetchSemanticsNodes()
                    val form = forms.singleOrNull() ?: return reject("form_absent_or_duplicate")
                    if (node.config.getOrNull(SemanticsActions.OnClick)?.action == null ||
                        node.config.getOrNull(SemanticsProperties.Disabled) != null)
                        return reject("submit_not_actionable")
                    val rootNode = treeRootNode(node) ?: return reject("submit_root_unavailable")
                    val root = rootNode.id
                    if (treeRootId(footer) != root || treeRootId(form) != root || treeRootId(editor) != root)
                        return reject("foreign_compose_root")
                    val after = submitWindow() ?: return reject("ime_changed_during_sample")
                    if (before != after) return reject("window_geometry_changed")
                    val clipped = node.boundsInRoot
                    val inWindow = node.boundsInWindow
                    val origin = node.positionInRoot
                    val windowOrigin = node.positionInWindow
                    val size = node.size
                    val footerBounds = footer.boundsInWindow
                    val footerRootBounds = footer.boundsInRoot
                    val footerOrigin = footer.positionInRoot
                    val footerWindowOrigin = footer.positionInWindow
                    val footerSize = footer.size
                    val formBounds = form.boundsInWindow
                    val formSize = form.size
                    fun finite(value: Float): Boolean = value.isFinite() && kotlin.math.abs(value) <= 1_000_000f
                    fun finiteRect(rect: androidx.compose.ui.geometry.Rect): Boolean =
                        listOf(rect.left, rect.top, rect.right, rect.bottom).all(::finite)
                    fun finitePoint(point: androidx.compose.ui.geometry.Offset): Boolean =
                        finite(point.x) && finite(point.y)
                    // Validate all float geometry, including viewport/root
                    // origins and bounds, before any floor/ceil/int conversion.
                    if (!finiteRect(clipped) || !finiteRect(inWindow) || !finiteRect(footerBounds) || !finiteRect(formBounds) ||
                        !finiteRect(footerRootBounds) || !finiteRect(form.boundsInRoot) || !finiteRect(rootNode.boundsInRoot) ||
                        !finiteRect(rootNode.boundsInWindow) || !finitePoint(origin) || !finitePoint(windowOrigin) ||
                        !finitePoint(footerOrigin) || !finitePoint(footerWindowOrigin) ||
                        !finitePoint(form.positionInRoot) || !finitePoint(form.positionInWindow) ||
                        !finitePoint(rootNode.positionInRoot) || !finitePoint(rootNode.positionInWindow) ||
                        !finite(after.originX.toFloat()) || !finite(after.originY.toFloat()) ||
                        !finite(size.width.toFloat()) || !finite(size.height.toFloat()) ||
                        !finite(footerSize.width.toFloat()) || !finite(footerSize.height.toFloat()) ||
                        !finite(formSize.width.toFloat()) || !finite(formSize.height.toFloat()))
                        return reject("nonfinite_or_extreme_geometry")
                    fun same(a: Float, b: Float) = kotlin.math.abs(a - b) <= 1f
                    fun screenRect(rect: androidx.compose.ui.geometry.Rect): Rect = Rect(
                        kotlin.math.floor(rect.left).toInt() + after.originX,
                        kotlin.math.floor(rect.top).toInt() + after.originY,
                        kotlin.math.ceil(rect.right).toInt() + after.originX,
                        kotlin.math.ceil(rect.bottom).toInt() + after.originY
                    )
                    val target = screenRect(inWindow)
                    val footerArea = screenRect(footerBounds)
                    val formArea = screenRect(formBounds)
                    val fullFooterLayout = androidx.compose.ui.geometry.Rect(footerWindowOrigin.x, footerWindowOrigin.y,
                        footerWindowOrigin.x + footerSize.width, footerWindowOrigin.y + footerSize.height)
                    if (!finiteRect(fullFooterLayout)) return reject("nonfinite_footer_layout")
                    val fullFooterArea = screenRect(fullFooterLayout)
                    geometry = "layout=${size.width}x${size.height}," +
                        "clipped=${clipped.width.toInt()}x${clipped.height.toInt()}," +
                        "target=${target.width()}x${target.height()},footer=${footerArea.width()}x${footerArea.height()}," +
                        "footer_layout=${footerSize.width}x${footerSize.height},form=${formArea.width()}x${formArea.height()}," +
                        "visible_window=${after.visible.width()}x${after.visible.height()},ime_bottom=${after.imeBottom}"
                    // Clipped bounds alone are not the full actual layout. The
                    // entire button must be visible, not a center of a clipped
                    // fragment. Compare with the documented un-clipped layout
                    // (positionInRoot + size), and both window/viewport bounds.
                    val density = launched.resources.displayMetrics.density
                    if (!finite(density) || density <= 0f) return reject("invalid_density")
                    val minimum = kotlin.math.ceil(48f * density).toInt()
                    if (!same(clipped.left, origin.x) || !same(clipped.top, origin.y) ||
                        !same(clipped.width, size.width.toFloat()) || !same(clipped.height, size.height.toFloat()) ||
                        !same(inWindow.left, windowOrigin.x) || !same(inWindow.top, windowOrigin.y) ||
                        !same(inWindow.width, size.width.toFloat()) || !same(inWindow.height, size.height.toFloat()))
                        return reject("submit_layout_clipped")
                    if (target.width() < minimum || target.height() < minimum)
                        return reject("submit_touch_target_too_small")
                    // The footer itself must be fully laid out, not a clipped
                    // fragment that happens to contain a visible primary button.
                    if (footerSize.width <= 0 || footerSize.height <= 0 ||
                        !same(footerRootBounds.left, footerOrigin.x) || !same(footerRootBounds.top, footerOrigin.y) ||
                        !same(footerRootBounds.width, footerSize.width.toFloat()) || !same(footerRootBounds.height, footerSize.height.toFloat()) ||
                        !same(footerBounds.left, footerWindowOrigin.x) || !same(footerBounds.top, footerWindowOrigin.y) ||
                        !same(footerBounds.width, footerSize.width.toFloat()) || !same(footerBounds.height, footerSize.height.toFloat()) ||
                        footerArea != fullFooterArea) return reject("footer_layout_clipped")
                    if (target.isEmpty || footerArea.isEmpty || !footerArea.contains(target))
                        return reject("outside_provider_footer")
                    if (formSize.width <= 0 || formSize.height <= 0 || formArea.isEmpty ||
                        formBounds.right <= formBounds.left || formBounds.bottom <= formBounds.top ||
                        formBounds.bottom > footerBounds.top || formArea.bottom > footerArea.top + 1)
                        return reject("footer_overlaps_or_replaces_form")
                    if (!after.visible.contains(target) || !after.visible.contains(footerArea))
                        return reject("outside_visible_window_above_ime")
                    return SubmitPin(node.id, root, footer.id, form.id, target, footerArea, formArea, after)
                }
                val deadline = SystemClock.uptimeMillis() + 8_000
                var stable: SubmitPin? = null
                var stableSince = 0L
                var samples = 0
                var chosen: SubmitPin? = null
                try {
                    while (chosen == null && SystemClock.uptimeMillis() < deadline) {
                        val current = pin()
                        val now = SystemClock.uptimeMillis()
                        if (current == null || current != stable) {
                            if (current != null && stable != null) reject("submit_pin_changed")
                            stable = current
                            stableSince = now
                            samples = if (current == null) 0 else 1
                        } else samples++
                        if (current != null && samples >= 4 && now - stableSince >= 400 &&
                            SystemClock.uptimeMillis() < deadline) {
                            if (pin() == current) chosen = current
                            else {
                                reject("submit_final_pin_changed")
                                stable = null
                                samples = 0
                            }
                        }
                        if (chosen == null) SystemClock.sleep(100)
                    }
                } finally {
                    reportGeometry()
                }
                val selected = checkNotNull(chosen) { "No fully visible stable provider footer button above real IME" }
                assertSamePositioningState()
                val baseline = submitState()
                reportSubmitState(tag, "before_touch", beforeScroll, baseline)
                assertEquals(expectedPriorRequests, baseline.accepted)
                assertEquals(expectedPriorRequests, baseline.completed)
                assertFalse("A provider test is already running", baseline.testing)
                assertEquals("Provider draft changed while preparing touch", beforeScroll.draft, baseline.draft)
                assertEquals("Provider discovery changed while preparing touch", beforeScroll.discovery, baseline.discovery)
                val dispatchPin = pin()
                if (dispatchPin != selected) {
                    reject("submit_dispatch_pin_changed")
                    reportGeometry()
                    error("Provider submit target changed before the sole physical touch")
                }
                assertSamePositioningState()
                assertTrue("Provider submit proof exceeded deadline", SystemClock.uptimeMillis() < deadline)
                val pointer = arrayOf(MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                })
                val coords = arrayOf(MotionEvent.PointerCoords().apply {
                    x = selected.target.exactCenterX()
                    y = selected.target.exactCenterY()
                    pressure = 1f
                    size = 1f
                })
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        1, pointer, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try {
                        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, event.source)
                        assertEquals(MotionEvent.TOOL_TYPE_FINGER, event.getToolType(0))
                        assertTrue("Physical provider submit input was not delivered", automation.injectInputEvent(event, true))
                    } finally { event.recycle() }
                }
                phase("provider_submit_physical_touch_delivered")
                reportSubmitState(tag, "immediately_after_touch", baseline, submitState())
                return baseline
            }
            fun assertProviderEditReleased(marker: String) {
                // Do not scroll back to the field after submission: scrolling
                // mutates layout during the IME transition. Observe only, after
                // the real request/activation has settled. A single zero inset
                // can precede the final window/IME animation state.
                val reasons = linkedMapOf<String, Int>()
                fun count(reason: String) {
                    reasons[reason] = (reasons[reason] ?: 0) + 1
                }
                fun report() {
                    inst.sendStatus(2, Bundle().apply {
                        putString("provider_fixture_edit_release_stage", marker)
                        putString("provider_fixture_edit_release_reason_counts",
                            reasons.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none=0" })
                    })
                }
                fun hidden(ime: EditIme): Boolean {
                    if (!ime.known) count("insets_unknown")
                    if (ime.visible) count("ime_visible")
                    if (ime.bottom != 0) count("ime_nonzero_inset")
                    if (!ime.focused) count("window_unfocused")
                    return ime.known && !ime.visible && ime.bottom == 0 && ime.focused
                }
                fun sample(): Int? {
                    check(compose.mainClock.autoAdvance)
                    compose.waitForIdle()
                    val before = hidden(editIme())
                    val nodes = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_id"))
                        .fetchSemanticsNodes()
                    val editor = nodes.singleOrNull()
                    val focus = editor?.config?.getOrNull(SemanticsProperties.Focused)
                    if (editor == null) count(if (nodes.isEmpty()) "editor_absent" else "editor_duplicate")
                    else if (focus == null) count("editor_focus_unknown")
                    else if (focus) count("editor_focused")
                    // The frame and external insets must describe the same
                    // settled observation, not opposite sides of a transition.
                    val after = hidden(editIme())
                    return if (before && after && editor != null && focus == false) editor.id else null
                }
                val deadline = SystemClock.uptimeMillis() + 8_000
                var stableEditor: Int? = null
                var stableSince = 0L
                var samples = 0
                var verified = false
                try {
                    while (!verified && SystemClock.uptimeMillis() < deadline) {
                        val editor = sample()
                        val now = SystemClock.uptimeMillis()
                        if (editor == null || editor != stableEditor) {
                            if (editor != null && stableEditor != null) count("editor_identity_changed")
                            stableEditor = editor
                            stableSince = now
                            samples = if (editor == null) 0 else 1
                        } else {
                            samples++
                        }
                        if (editor != null && samples >= 4 && now - stableSince >= 400 &&
                            SystemClock.uptimeMillis() < deadline) {
                            val finalEditor = sample()
                            if (finalEditor == editor && SystemClock.uptimeMillis() < deadline) verified = true
                            else {
                                count("final_sample_changed_or_late")
                                stableEditor = null
                                samples = 0
                            }
                        }
                        if (!verified && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
                    }
                } finally {
                    report()
                }
                if (!verified) {
                    phase("provider_submit_ime_not_hidden")
                    error("Provider submission did not establish stable hidden IME and unfocused editor within the deadline")
                }
                phase(marker)
            }
            fun checkedFixtureProgress(): Int {
                // Surface failed request assertions as their own failure rather
                // than hiding them in a UI waitUntil timeout.
                if (exchange.isDone) exchange.get(0, TimeUnit.MILLISECONDS)
                return completedRequests.get()
            }
            fun awaitTestCallback(baseline: SubmitState, expectedRequests: Int) {
                try {
                    compose.waitUntil(timeoutMillis = 12_000) {
                        checkedFixtureProgress()
                        !vm.uiState.isTestingConnection && vm.uiState.connectionTestMessage != null
                    }
                    compose.waitUntil(timeoutMillis = 2_000) { checkedFixtureProgress() >= expectedRequests }
                } finally {
                    reportSubmitState("provider_test", "callback_wait_end", baseline, submitState())
                }
            }
            fun awaitActivationCallback(baseline: SubmitState) {
                try {
                    compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
                } finally {
                    reportSubmitState("provider_activate", "callback_wait_end", baseline, submitState())
                }
            }
            fun assertFeedbackDetails(label: String, kind: ProviderFeedbackKind, vararg messages: String) {
                assertEquals(kind, vm.uiState.providerFeedbackKind)
                val button = compose.onNodeWithTag("provider_status_details")
                    .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                val area = button.getBoundsInRoot()
                assertEquals(button.getUnclippedBoundsInRoot(), area)
                assertTrue(area.right - area.left >= 48.dp && area.bottom - area.top >= 48.dp)
                compose.onNodeWithText(label).assertIsDisplayed()
                compose.onNodeWithContentDescription("Provider status: $label. Show details").assertIsDisplayed()
                assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_test_status"))
                    .fetchSemanticsNodes().isEmpty())
                val before = submitState()
                button.performTouchInput { click() }
                compose.onNodeWithTag("provider_test_status").assertIsDisplayed()
                messages.forEach { text -> compose.onNodeWithText(text, substring = true).assertIsDisplayed() }
                val close = compose.onNodeWithTag("provider_status_close").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                val closeArea = close.getBoundsInRoot()
                assertEquals(close.getUnclippedBoundsInRoot(), closeArea)
                assertTrue(closeArea.right - closeArea.left >= 48.dp && closeArea.bottom - closeArea.top >= 48.dp)
                close.performTouchInput { click() }
                compose.waitForIdle()
                assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_test_status"))
                    .fetchSemanticsNodes().isEmpty())
                assertEquals("Viewing feedback must not dispatch a request, edit the draft or change activation", before, submitState())
            }
            // Open the real Chat header switcher. It must not activate a legacy draft.
            compose.onNodeWithText("Local GGUF").performClick()
            compose.onNodeWithTag("engine_cloud_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.activeTab == AgentTab.MODELS }
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            assertEquals("legacy-unverified-fixture", settings.openAiApiModel)

            // No category click, manual scroll, or fake tab assignment: the
            // actual Cloud switcher route must already open Providers.
            assertEquals(ModelsSection.PROVIDERS, vm.uiState.modelsSection)
            compose.onNodeWithTag("provider_picker").assertIsDisplayed()
            assertFeedbackDetails("Needs test", ProviderFeedbackKind.NEEDS_TEST,
                "Test provider settings before activation.")
            assertEquals(0, checkedFixtureProgress())
            phase("provider_setup_route_and_visible_feedback")
            control("provider_picker").performClick()
            compose.onNodeWithTag("provider_option_OLLAMA").performClick()
            control("provider_base_url").performTextReplacement("http://127.0.0.1:${socket.localPort}/v1")
            assertEquals("", vm.uiState.apiModel)
            control("provider_activate").assertIsNotEnabled()
            control("provider_discover").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) {
                checkedFixtureProgress()
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_search"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("provider_model_search").performTextInput("fixture-35")
            compose.onNodeWithTag("provider_model_option_fixture-35").performClick()
            assertEquals("fixture-35", vm.uiState.apiModel)
            focusProviderModelForSubmit("test_404_ime_visible_before_submit")
            val unavailableSubmit = clickProviderSubmitWithVisibleIme("provider_test", expectedPriorRequests = 1)
            try {
                compose.waitUntil(timeoutMillis = 8_000) {
                    acceptedRequests.get() == 2 && vm.uiState.isTestingConnection &&
                        vm.uiState.connectionTestMessage?.contains("Test output limit: 4096 tokens.") == true
                }
                assertEquals(1, checkedFixtureProgress())
                assertProviderEditReleased("test_pending_ime_hidden_focus_released")
                assertFeedbackDetails("Testing…", ProviderFeedbackKind.TESTING,
                    "Test output limit: 4096 tokens.")
                assertTrue(vm.uiState.isTestingConnection)
                assertEquals(1, checkedFixtureProgress())
                phase("provider_pending_feedback_visible")
            } finally {
                allowUnavailableResponse.countDown()
            }
            awaitTestCallback(unavailableSubmit, expectedRequests = 2)
            assertProviderEditReleased("test_404_ime_hidden_focus_released")
            assertEquals(2, checkedFixtureProgress())
            assertTrue("Expected exact HTTP 404 result: ${vm.uiState.connectionTestMessage}",
                vm.uiState.connectionTestMessage?.contains("HTTP 404") == true)
            assertFalse(vm.uiState.connectionTestMessage.orEmpty().contains("fixture-private-error"))
            assertFeedbackDetails("Test failed", ProviderFeedbackKind.TEST_FAILED,
                "HTTP 404", "Test output limit: 4096 tokens.")
            assertProviderEditReleased("test_404_feedback_closed_ime_hidden")
            phase("provider_404_feedback_visible")
            control("provider_activate").assertIsNotEnabled()
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)

            control("provider_model_id").performTextReplacement("fixture-01")
            control("provider_activate").assertIsNotEnabled()
            focusProviderModelForSubmit("test_sse_ime_visible_before_submit")
            val availableSubmit = clickProviderSubmitWithVisibleIme("provider_test", expectedPriorRequests = 2)
            awaitTestCallback(availableSubmit, expectedRequests = 3)
            assertProviderEditReleased("test_sse_ime_hidden_focus_released")
            assertEquals(3, checkedFixtureProgress())
            assertTrue("Expected successful SSE verification: ${vm.uiState.connectionTestMessage}",
                vm.uiState.canActivateProvider)
            assertFeedbackDetails("Test passed", ProviderFeedbackKind.TEST_PASSED,
                "Chat test passed at this limit.", "Test output limit: 4096 tokens.")
            assertProviderEditReleased("test_sse_feedback_closed_ime_hidden")
            phase("provider_sse_feedback_visible")
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            // Focus the exact verified model field without editing it. A
            // successful Activate must release editing focus itself, not rely
            // on a test-generated Back or external keyboard dismissal.
            focusProviderModelForSubmit("activate_ime_visible_before_submit")
            val activationSubmit = clickProviderSubmitWithVisibleIme("provider_activate", expectedPriorRequests = 3)
            awaitActivationCallback(activationSubmit)
            assertProviderEditReleased("activate_ime_hidden_focus_released")
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertEquals("http://127.0.0.1:${socket.localPort}/v1", settings.openAiApiBase)
            assertTrue(settings.hasVerifiedCloudConfig())
            assertEquals(3, exchange.get(8, TimeUnit.SECONDS))
            inst.sendStatus(2, Bundle().apply { putString("provider_fixture_phase", "http_404_sse_activation_receipt_verified") })
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_HTTP_DISCOVERY_35_404_DENIED_SSE_ACTIVATED_RECEIPT_VERIFIED")

            // Real category navigation must not edit, re-test, duplicate the
            // submit controls or change the exact persisted provider receipt.
            val receiptBeforeSections = checkNotNull(prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
            val draftBeforeSections = vm.uiState.providerDraftRevision
            val discoveryBeforeSections = vm.uiState.providerDiscoveryRevision
            val statusBeforeSections = vm.uiState.connectionTestMessage
            fun footerAbsent() {
                for (tag in listOf("provider_submit_footer", "provider_test", "provider_activate", "provider_status_details")) {
                    assertTrue(compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isEmpty())
                }
            }
            modelsSection("installed")
            compose.onNodeWithText("On-Device Edge Models").assertIsDisplayed()
            footerAbsent()
            modelsSection("discover")
            compose.onNodeWithTag("models_screen_list").performScrollToKey("hf_discovery")
            footerAbsent()
            modelsSection("providers")
            compose.onNodeWithTag("provider_submit_footer").assertIsDisplayed()
            compose.onNodeWithTag("models_screen_list").performScrollToKey("cloud_provider")
            control("provider_picker").assertIsDisplayed()
            assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
            assertEquals(draftBeforeSections, vm.uiState.providerDraftRevision)
            assertEquals(discoveryBeforeSections, vm.uiState.providerDiscoveryRevision)
            assertEquals(statusBeforeSections, vm.uiState.connectionTestMessage)
            assertTrue(settings.hasVerifiedCloudConfig())
            assertTrue("Provider receipt changed across Models navigation",
                receiptBeforeSections == prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
            assertEquals(InferenceSource.OPENAI_COMPAT, settings.inferenceSource)
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertEquals("http://127.0.0.1:${socket.localPort}/v1", settings.openAiApiBase)
            assertEquals(3, checkedFixtureProgress())
            phase("models_navigation_receipt_preserved")


            // Compose removes navigation while keyboard insets are positive.
            // A one-shot inset read or a briefly materialized semantics node
            // is not a stable touch target: observe real state until settled.
            val receiptBeforeNavigation = checkNotNull(prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
            val draftRevisionBeforeNavigation = vm.uiState.providerDraftRevision
            val discoveryRevisionBeforeNavigation = vm.uiState.providerDiscoveryRevision
            data class ImeSample(val known: Boolean, val visible: Boolean, val bottom: Int, val focused: Boolean)
            fun readIme(): ImeSample {
                lateinit var sample: ImeSample
                inst.runOnMainSync {
                    assertTrue("Provider fixture lost its owning activity",
                        MainActivity.activeInstance === launched && !launched.isDestroyed)
                    assertEquals("Navigation must not leave Models before the explicit tap",
                        AgentTab.MODELS, vm.uiState.activeTab)
                    assertEquals(draftRevisionBeforeNavigation, vm.uiState.providerDraftRevision)
                    assertEquals(discoveryRevisionBeforeNavigation, vm.uiState.providerDiscoveryRevision)
                    assertTrue("Provider identity changed before explicit navigation",
                        settings.inferenceSource == InferenceSource.OPENAI_COMPAT &&
                            settings.providerPreset == "OLLAMA" && settings.openAiApiModel == "fixture-01" &&
                            settings.openAiApiBase == "http://127.0.0.1:${socket.localPort}/v1" &&
                            settings.hasVerifiedCloudConfig() && receiptBeforeNavigation ==
                            prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
                    val insets = ViewCompat.getRootWindowInsets(launched.window.decorView)
                    val ime = WindowInsetsCompat.Type.ime()
                    sample = ImeSample(insets != null, insets?.isVisible(ime) == true,
                        insets?.getInsets(ime)?.bottom ?: 0, launched.hasWindowFocus())
                }
                return sample
            }
            data class NavPin(
                val windowId: Int, val packageName: String, val rootClass: String?,
                val rootResource: String?, val window: Rect, val target: Rect
            )
            fun nodeBounds(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }
            // Fixed capability/geometry categories only. Never log node
            // text, provider fields, prompt, receipt, or response content.
            val reasonCounts = linkedMapOf<String, Int>()
            fun reject(reason: String): NavPin? {
                reasonCounts[reason] = (reasonCounts[reason] ?: 0) + 1
                return null
            }
            fun reportNavReasons() {
                inst.sendStatus(2, Bundle().apply {
                    putString("provider_fixture_nav_reason_counts",
                        reasonCounts.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none=0" })
                })
            }
            fun imeReason(sample: ImeSample): String = when {
                !sample.known -> "ime_unknown"
                sample.visible || sample.bottom > 0 -> "ime_visible_or_inset"
                !sample.focused -> "window_unfocused"
                else -> "ime_hidden"
            }
            fun rejectReopenedIme(sample: ImeSample) {
                if (sample.known && (sample.visible || sample.bottom > 0)) {
                    reject("ime_reopened_after_submit")
                    reportNavReasons()
                    error("Provider submission did not keep the IME closed")
                }
            }
            fun liveNavPin(): NavPin? {
                // External accessibility observations must follow actual
                // Compose frame/layout settling (the test rule controls its clock).
                check(compose.mainClock.autoAdvance)
                compose.waitForIdle()
                val ime = readIme()
                rejectReopenedIme(ime)
                if (!ime.known || ime.visible || ime.bottom != 0 || !ime.focused) return reject(imeReason(ime))
                val root = automation.rootInActiveWindow ?: return reject("no_active_root")
                val pkg = context.packageName
                val id = root.windowId
                if (root.packageName?.toString() != pkg) return reject("foreign_root")
                if (!root.refresh()) return reject("root_refresh")
                if (root.windowId != id || root.packageName?.toString() != pkg) return reject("root_identity_changed")
                val window = nodeBounds(root)
                val rootClass = root.className?.toString()
                val rootResource = root.viewIdResourceName
                if (window.isEmpty) return reject("root_bounds")
                fun rootMatches(candidate: AccessibilityNodeInfo?, refresh: Boolean): Boolean {
                    if (candidate == null || candidate.windowId != id ||
                        candidate.packageName?.toString() != pkg) return false
                    if (refresh && !candidate.refresh()) return false
                    return candidate.windowId == id && candidate.packageName?.toString() == pkg &&
                        candidate.className?.toString() == rootClass &&
                        candidate.viewIdResourceName == rootResource && nodeBounds(candidate) == window &&
                        automation.windows.singleOrNull { it.id == id && it.isActive &&
                            it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
                            ?.packageName?.toString() == pkg
                }
                fun owned(node: AccessibilityNodeInfo): Boolean =
                    node.windowId == id && node.packageName?.toString() == pkg
                val minimumTouchPx = kotlin.math.ceil(48f * launched.resources.displayMetrics.density).toInt()
                fun exactTarget(node: AccessibilityNodeInfo): Boolean {
                    val bounds = nodeBounds(node)
                    return owned(node) && node.viewIdResourceName == "silentexec_nav_chat" &&
                        node.isVisibleToUser && node.isEnabled && node.isClickable &&
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } &&
                        !bounds.isEmpty && window.contains(bounds) &&
                        bounds.width() >= minimumTouchPx && bounds.height() >= minimumTouchPx
                }
                // Android accessibility may expose a Compose tab's visible Text on a
                // descendant rather than its tagged selectable container. Require the
                // full exact label inside that same live target, never an ID alone.
                fun exactVisibleLabel(target: AccessibilityNodeInfo): Boolean {
                    val bounds = nodeBounds(target)
                    val pending = ArrayDeque<AccessibilityNodeInfo>()
                    pending.add(target)
                    var count = 0
                    var found = false
                    while (pending.isNotEmpty()) {
                        if (++count > 64) return false
                        val node = pending.removeFirst()
                        if (!owned(node) || !node.refresh() || !owned(node)) return false
                        if (count > 1 && (node.isClickable ||
                                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })) return false
                        val nodeRect = nodeBounds(node)
                        if (node.isVisibleToUser && node.isEnabled &&
                            !nodeRect.isEmpty && bounds.contains(nodeRect) &&
                            (node.text?.toString() == "Chat" || node.contentDescription?.toString() == "Chat")) {
                            found = true
                        }
                        val children = node.childCount
                        if (children > 64 - count - pending.size) return false
                        for (i in 0 until children) {
                            val child = node.getChild(i) ?: return false
                            if (!owned(child)) return false
                            pending.add(child)
                        }
                    }
                    return found && owned(target) && exactTarget(target) && nodeBounds(target) == bounds
                }
                if (!rootMatches(root, refresh = false)) return reject("initial_root_identity")
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                var visited = 0
                val matches = mutableListOf<AccessibilityNodeInfo>()
                while (nodes.isNotEmpty()) {
                    if (visited++ >= 512) return reject("node_cap")
                    val node = nodes.removeFirst()
                    // Reject the entire sample for incomplete/foreign trees,
                    // not merely the offending child. Refresh all live nodes.
                    if (!owned(node)) return reject("foreign_node")
                    if (!node.refresh()) return reject("node_refresh")
                    if (!owned(node)) return reject("node_identity_changed")
                    if (visited == 1 && !rootMatches(node, refresh = false)) return reject("root_changed_in_tree")
                    if (node.viewIdResourceName == "silentexec_nav_chat") {
                        if (!exactVisibleLabel(node)) return reject("nav_label_subtree")
                        if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable ||
                            node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                            return reject("nav_actionability")
                        if (!exactTarget(node)) return reject("nav_bounds")
                        matches.add(node)
                    }
                    val childCount = node.childCount
                    if (childCount > 512 - visited - nodes.size) return reject("child_cap")
                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: return reject("missing_child")
                        if (!owned(child)) return reject("foreign_child")
                        nodes.add(child)
                    }
                }
                val target = matches.singleOrNull() ?: return reject(if (matches.isEmpty()) "nav_absent" else "nav_duplicate")
                val bounds = nodeBounds(target)
                if (!target.refresh() || !exactTarget(target) || !exactVisibleLabel(target) ||
                    nodeBounds(target) != bounds) return reject("nav_refresh")
                if (!rootMatches(automation.rootInActiveWindow, refresh = true)) return reject("final_root_identity")
                val finalIme = readIme()
                rejectReopenedIme(finalIme)
                if (!finalIme.known || finalIme.visible || finalIme.bottom != 0 || !finalIme.focused) return reject(imeReason(finalIme))
                return NavPin(id, pkg, rootClass, rootResource, window, bounds)
            }
            val initialIme = readIme()
            if (initialIme.visible && initialIme.bottom > 0) {
                phase("ime_present_before_navigation")
                android.util.Log.i("ProviderActivationFixture", "PROVIDER_IME_PRESENT_BEFORE_NAVIGATION")
            } else {
                phase("ime_zero_or_unknown_before_navigation")
                android.util.Log.i("ProviderActivationFixture", "PROVIDER_IME_ZERO_OR_UNKNOWN_BEFORE_NAVIGATION")
            }
            rejectReopenedIme(initialIme)
            var stableBounds: NavPin? = null
            var stableSince = 0L
            var stableSamples = 0
            var target: NavPin? = null
            val deadline = SystemClock.uptimeMillis() + 12_000
            while (target == null && SystemClock.uptimeMillis() < deadline) {
                // Do not hide a reappearing keyboard in this product UX test.
                // The explicit provider button must release focus itself.
                val fresh = readIme()
                rejectReopenedIme(fresh)
                val bounds = if (fresh.known && !fresh.visible && fresh.bottom == 0 && fresh.focused)
                    liveNavPin() else reject(imeReason(fresh))
                val now = SystemClock.uptimeMillis()
                if (bounds == null || bounds != stableBounds) {
                    if (bounds != null && stableBounds != null) reject("pin_changed")
                    stableBounds = bounds
                    stableSince = now
                    stableSamples = if (bounds == null) 0 else 1
                } else {
                    stableSamples++
                }
                if (bounds != null && stableSamples >= 4 && now - stableSince >= 400) {
                    // Reacquire once, without touching, immediately before
                    // dispatch. A vanished/replaced target returns to polling.
                    val finalIme = readIme()
                    rejectReopenedIme(finalIme)
                    val finalBounds = if (finalIme.known && !finalIme.visible &&
                        finalIme.bottom == 0 && finalIme.focused) liveNavPin() else reject(imeReason(finalIme))
                    if (finalBounds == bounds) target = finalBounds
                    else {
                        reject("pin_final_changed")
                        stableBounds = null
                        stableSamples = 0
                    }
                }
                if (target == null) SystemClock.sleep(100)
            }
            reportNavReasons()
            val tapPin = checkNotNull(target) { "No stable owned Chat navigation target after IME settling" }
            val tapBounds = tapPin.target
            phase("nav_stable_owned_geometry")
            val dispatchIme = readIme()
            rejectReopenedIme(dispatchIme)
            assertTrue("IME returned before the physical navigation input", dispatchIme.known &&
                !dispatchIme.visible && dispatchIme.bottom == 0 && dispatchIme.focused)
            val dispatchPin = liveNavPin()
            if (dispatchPin != tapPin) {
                reject("pin_dispatch_changed")
                reportNavReasons()
            }
            assertEquals("Chat navigation moved before dispatch", tapPin, dispatchPin)
            assertTrue(settings.hasVerifiedCloudConfig())
            assertTrue("Navigation proof exceeded its bounded deadline", SystemClock.uptimeMillis() < deadline)
            val pointer = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = tapBounds.exactCenterX()
                y = tapBounds.exactCenterY()
                pressure = 1f
                size = 1f
            })
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    1, pointer, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    assertEquals(InputDevice.SOURCE_TOUCHSCREEN, event.source)
                    assertEquals(MotionEvent.TOOL_TYPE_FINGER, event.getToolType(0))
                    assertTrue("Physical Chat navigation input was not delivered",
                        automation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            phase("nav_physical_touch_delivered")
            // The actual Chat switcher now restores the already verified exact stored config.
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.activeTab == AgentTab.CHAT }
            compose.onNodeWithText("OLLAMA · fixture-01").performClick()
            compose.onNodeWithTag("engine_local_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OFFLINE }
            compose.onNodeWithText("Local GGUF").performClick()
            compose.onNodeWithTag("engine_cloud_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertTrue(settings.hasVerifiedCloudConfig())
            // The normal Models tab must still return to Installed after
            // leaving Providers, without erasing the verified cloud receipt.
            compose.onNodeWithTag("silentexec_nav_models").assertIsDisplayed().assertIsEnabled()
                .assertHasClickAction().performTouchInput { click() }
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.activeTab == AgentTab.MODELS }
            assertEquals(ModelsSection.INSTALLED, vm.uiState.modelsSection)
            compose.onNodeWithText("On-Device Edge Models").assertIsDisplayed()
            footerAbsent()
            assertTrue(settings.hasVerifiedCloudConfig())
            assertEquals(3, checkedFixtureProgress())
            phase("ordinary_models_route_installed")
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_UI_DISCOVERY_35_404_DENIED_SSE_VERIFIED_ACTIVATED")
        } finally {
            allowUnavailableResponse.countDown()
            try {
                activity?.let { inst.runOnMainSync { it.finish() } }
            } finally {
                try {
                    socket.close()
                    exchange.cancel(true)
                    val restore = prefs.edit()
                    saved.forEach { (key, value) ->
                        when (value) {
                            null -> restore.remove(key)
                            is String -> restore.putString(key, value)
                            is Boolean -> restore.putBoolean(key, value)
                            is Int -> restore.putInt(key, value)
                            else -> error("Unexpected stored preference type")
                        }
                    }
                    assertTrue(restore.commit())
                } finally {
                    automation.serviceInfo = automation.serviceInfo.apply { flags = oldAccessibilityFlags }
                }
            }
        }
    }
    @Test fun androidKeyStoreRoundTripAndMissingReceiptDoesNotModifyLegacyStorage() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerAcceptance") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(
            AppSettings.KEY_PROVIDER_PRESET, AppSettings.KEY_OPENAI_API_BASE,
            AppSettings.KEY_OPENAI_API_MODEL, AppSettings.KEY_OPENAI_API_KEY,
            AppSettings.KEY_INFERENCE_SOURCE, AppSettings.KEY_CLOUD_VERIFIED_PRESET,
            AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT
        )
        val before = keys.associateWith { prefs.getString(it, null) }
        try {
            val legacy = "synthetic-legacy-fixture-key"
            assertTrue(prefs.edit()
                .putString(AppSettings.KEY_PROVIDER_PRESET, "GEMINI")
                .putString(AppSettings.KEY_OPENAI_API_BASE, "https://legacy.fixture.invalid/v1")
                .putString(AppSettings.KEY_OPENAI_API_MODEL, "legacy-fixture")
                .putString(AppSettings.KEY_OPENAI_API_KEY, legacy)
                .putString(AppSettings.KEY_INFERENCE_SOURCE, InferenceSource.OPENAI_COMPAT.name)
                .remove(AppSettings.KEY_CLOUD_VERIFIED_PRESET)
                .remove(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT)
                .commit())
            assertFalse(settings.activateVerifiedCloudConfig())
            assertEquals(InferenceSource.OPENAI_COMPAT, settings.inferenceSource)
            assertEquals(legacy, prefs.getString(AppSettings.KEY_OPENAI_API_KEY, ""))

            // Test the real AndroidKeyStore persistence boundary, never contact these fixture hosts.
            val key = "synthetic-key-for-android-keystore-fixture"
            assertTrue(settings.saveVerifiedCloudConfig(
                "GEMINI", "https://fixture.invalid/v1", "synthetic-model", key
            ).isSuccess)
            val ciphertext = checkNotNull(prefs.getString(AppSettings.KEY_OPENAI_API_KEY, null))
            assertTrue(ciphertext.startsWith("enc:v1:"))
            assertFalse(ciphertext.contains(key))
            assertEquals(key, settings.openAiApiKey)
            val receipt = checkNotNull(prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
            assertEquals(64, receipt.length)
            assertFalse(receipt.contains(key))
            assertTrue(settings.hasVerifiedCloudConfig())
            settings.inferenceSource = InferenceSource.OFFLINE
            assertTrue(settings.activateVerifiedCloudConfig())
            assertEquals(key, settings.openAiApiKey)

            // A ciphertext change, even outside the usual setters, invalidates exact receipt.
            assertTrue(prefs.edit().putString(AppSettings.KEY_OPENAI_API_KEY, legacy).commit())
            settings.inferenceSource = InferenceSource.OFFLINE
            assertFalse(settings.hasVerifiedCloudConfig())
            assertFalse(settings.activateVerifiedCloudConfig())
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_ANDROID_KEYSTORE_ROUNDTRIP_LEGACY_UNCHANGED_RECEIPT_REJECTS_EDIT")
        } finally {
            val restore = prefs.edit()
            before.forEach { (k, v) -> if (v == null) restore.remove(k) else restore.putString(k, v) }
            assertTrue(restore.commit())
        }
    }

    @Test fun testedUnsavedProviderSurvivesRealRecreationButFreshOwnerLoadsOnlyStoredConfig() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerAcceptance") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val application = context.applicationContext as android.app.Application
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(AppSettings.KEY_PROVIDER_PRESET, AppSettings.KEY_OPENAI_API_BASE,
            AppSettings.KEY_OPENAI_API_MODEL, AppSettings.KEY_OPENAI_API_KEY, AppSettings.KEY_INFERENCE_SOURCE,
            AppSettings.KEY_ONBOARDING_READINESS_SHOWN, AppSettings.KEY_ACTIVE_MODEL_FILE,
            AppSettings.KEY_CLOUD_VERIFIED_PRESET, AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT,
            AppSettings.KEY_MAX_OUTPUT_TOKENS)
        fun savedValues() = keys.associateWith { prefs.all[it] }
        val originalValues = savedValues()
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        socket.soTimeout = 25_000
        val draftBase = "http://127.0.0.1:${socket.localPort}/v1"
        val draftModel = "recreation-fixture-model"
        val storedBase = "https://stored.fixture.invalid/v1"
        val storedModel = "stored-fixture-model"
        val unsavedKey = "synthetic-unsaved-recreation-key-not-a-real-credential"
        val requests = AtomicInteger()
        val exchange = FutureTask(Callable {
            socket.accept().use { connection ->
                requests.incrementAndGet()
                connection.soTimeout = 5_000
                val input = DataInputStream(connection.getInputStream().buffered())
                @Suppress("DEPRECATION")
                fun line() = input.readLine() ?: error("Unexpected fixture HTTP EOF")
                check(line().startsWith("POST /v1/chat/completions "))
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val header = line()
                    if (header.isEmpty()) break
                    check(headers.size < 128 && header.length <= 8192)
                    val colon = header.indexOf(':')
                    check(colon > 0)
                    val name = header.substring(0, colon).lowercase(Locale.ROOT)
                    check(name != "authorization")
                    check(headers.put(name, header.substring(colon + 1).trim()) == null)
                }
                val body = org.json.JSONObject(input.readFixtureBody(headers).toString(Charsets.UTF_8))
                check(body.getString("model") == draftModel && body.getBoolean("stream"))
                check(body.getInt("max_tokens") == 4096)
                val payload = ("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\n" +
                    "data: [DONE]\n\n").toByteArray(Charsets.UTF_8)
                connection.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII))
                    write(payload)
                    flush()
                }
            }
            // Keep the listening socket open until verification completes;
            // no second request should be made by Activity recreation.
            true
        })
        Thread(exchange, "provider-recreation-loopback-fixture").apply { isDaemon = true; start() }

        fun vm(activity: MainActivity) = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
        fun resumed(activity: MainActivity) =
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).contains(activity)
        fun onMain(predicate: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = predicate() }
            return result
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (onMain(predicate)) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun launch(): MainActivity {
            val started = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            await("Provider fixture Activity did not become an admitted owner") {
                MainActivity.activeInstance === started && !started.isDestroyed &&
                    resumed(started) && vm(started).hasRuntimeAdmission()
            }
            return started
        }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("provider_recreation_fixture_phase", value)
        })
        // Read the actual OS-produced Bundle after recreation. Keep only a
        // reference to the in-memory test Bundle; never persist its contents.
        var saveOwner: MainActivity? = null
        var capturedState: Bundle? = null
        val observer = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) {
                if (activity === saveOwner) capturedState = outState
            }
        }
        fun recreate(previous: MainActivity, retained: SilentExecSessionViewModel): MainActivity {
            inst.runOnMainSync {
                saveOwner = previous
                capturedState = null
                previous.recreate()
            }
            await("Provider recreation did not retain the admitted ViewModel") {
                val active = MainActivity.activeInstance
                active != null && active !== previous && previous.isDestroyed &&
                    resumed(active) && vm(active) === retained && retained.hasRuntimeAdmission()
            }
            return checkNotNull(MainActivity.activeInstance)
        }
        fun containsBytes(bytes: ByteArray, needle: ByteArray): Boolean {
            if (needle.isEmpty() || needle.size > bytes.size) return false
            return (0..(bytes.size - needle.size)).any { start ->
                needle.indices.all { offset -> bytes[start + offset] == needle[offset] }
            }
        }
        fun assertUnsavedKeyAbsentFromBundle() {
            inst.runOnMainSync {
                val savedState = checkNotNull(capturedState)
                val parcel = android.os.Parcel.obtain()
                try {
                    parcel.writeBundle(savedState)
                    val bytes = parcel.marshall()
                    assertFalse("Unsaved provider credential must not appear in saved-state Bundle",
                        containsBytes(bytes, unsavedKey.toByteArray(Charsets.UTF_8)) ||
                            containsBytes(bytes, unsavedKey.toByteArray(Charsets.UTF_16LE)) ||
                            containsBytes(bytes, unsavedKey.toByteArray(Charsets.UTF_16BE)))
                } finally {
                    parcel.recycle()
                }
            }
        }

        application.registerActivityLifecycleCallbacks(observer)
        try {
            // Fixture-owned, offline saved configuration is intentionally
            // different from the later unsaved localhost draft.
            assertTrue(prefs.edit()
                .putString(AppSettings.KEY_PROVIDER_PRESET, "LOCAL_GGUF")
                .putString(AppSettings.KEY_OPENAI_API_BASE, storedBase)
                .putString(AppSettings.KEY_OPENAI_API_MODEL, storedModel)
                .putString(AppSettings.KEY_OPENAI_API_KEY, "")
                .putString(AppSettings.KEY_INFERENCE_SOURCE, InferenceSource.OFFLINE.name)
                .putString(AppSettings.KEY_ACTIVE_MODEL_FILE, "")
                .putBoolean(AppSettings.KEY_ONBOARDING_READINESS_SHOWN, true)
                .putInt(AppSettings.KEY_MAX_OUTPUT_TOKENS, 4096)
                .remove(AppSettings.KEY_CLOUD_VERIFIED_PRESET)
                .remove(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT)
                .commit())
            val storedValues = savedValues()
            val first = launch()
            lateinit var retained: SilentExecSessionViewModel
            inst.runOnMainSync {
                retained = vm(first)
                val state = retained.uiState
                assertEquals("LOCAL_GGUF", state.selectedPresetId)
                assertEquals(storedBase, state.apiBaseUrl)
                assertEquals(storedModel, state.apiModel)
                assertFalse(state.canActivateProvider)
                state.activeTab = AgentTab.MODELS
                state.modelsSection = ModelsSection.PROVIDERS
                state.selectedPresetId = "OLLAMA"
                state.apiBaseUrl = draftBase
                state.apiModel = draftModel
                assertEquals("", state.apiKey)
                // Exercise the same production callback as the Test chat
                // button; the transport receipt must come from actual SSE.
                MainActivity::class.java.getDeclaredMethod("testCloudConnection")
                    .apply { isAccessible = true }.invoke(first)
            }
            assertTrue(exchange.get(15, TimeUnit.SECONDS))
            await("Actual localhost SSE test did not verify the unsaved draft") {
                retained.uiState.canActivateProvider && !retained.uiState.isTestingConnection &&
                    retained.uiState.providerFeedbackKind == ProviderFeedbackKind.TEST_PASSED
            }
            var revision = -1L
            var discovery = -1L
            var feedback: String? = null
            inst.runOnMainSync {
                revision = retained.uiState.providerDraftRevision
                discovery = retained.uiState.providerDiscoveryRevision
                feedback = retained.uiState.connectionTestMessage
                assertNotNull(feedback)
                assertTrue(feedback.orEmpty().contains("4096"))
            }
            assertEquals(storedValues, savedValues())
            val second = recreate(first, retained)
            inst.runOnMainSync {
                val state = vm(second).uiState
                assertEquals("OLLAMA", state.selectedPresetId)
                assertEquals(draftBase, state.apiBaseUrl)
                assertEquals(draftModel, state.apiModel)
                assertEquals("", state.apiKey)
                assertEquals(AgentTab.MODELS, state.activeTab)
                assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
                assertEquals(revision, state.providerDraftRevision)
                assertEquals(discovery, state.providerDiscoveryRevision)
                assertEquals(ProviderFeedbackKind.TEST_PASSED, state.providerFeedbackKind)
                assertEquals(feedback, state.connectionTestMessage)
                assertTrue(state.canActivateProvider)
                assertFalse(state.isTestingConnection)
                assertFalse(state.storedCloudVerified)
                assertEquals(InferenceSource.OFFLINE, state.inferenceSource)
            }
            compose.waitForIdle()
            compose.onNodeWithTag("provider_activate").assertIsEnabled()
            assertEquals(storedValues, savedValues())
            assertFalse(settings.hasVerifiedCloudConfig())
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            evidence("tested_unsaved_draft_exact_revision_retained")

            // An explicit edit still invalidates the previous successful test.
            // This synthetic key must remain memory-only; never submit it.
            inst.runOnMainSync {
                retained.uiState.apiKey = unsavedKey
                assertFalse(retained.uiState.canActivateProvider)
                assertNull(retained.uiState.connectionTestMessage)
                assertTrue(retained.uiState.providerDraftRevision > revision)
            }
            val third = recreate(second, retained)
            inst.runOnMainSync {
                assertTrue("Retained credential must remain editable in memory", vm(third).uiState.apiKey == unsavedKey)
                assertFalse(vm(third).uiState.canActivateProvider)
                assertNull(vm(third).uiState.connectionTestMessage)
            }
            assertUnsavedKeyAbsentFromBundle()
            assertEquals(storedValues, savedValues())
            // A new, non-retained owner must hydrate stored configuration
            // without inheriting the unsaved (now unverified) draft.
            inst.runOnMainSync { third.finish() }
            await("Provider fixture Activity did not finish") { third.isDestroyed && MainActivity.activeInstance !== third }
            val fourth = launch()
            inst.runOnMainSync {
                val fresh = vm(fourth)
                assertNotSame(retained, fresh)
                assertEquals("LOCAL_GGUF", fresh.uiState.selectedPresetId)
                assertEquals(storedBase, fresh.uiState.apiBaseUrl)
                assertEquals(storedModel, fresh.uiState.apiModel)
                assertEquals("", fresh.uiState.apiKey)
                assertFalse(fresh.uiState.canActivateProvider)
                assertFalse(fresh.uiState.isTestingConnection)
                assertFalse(fresh.uiState.storedCloudVerified)
                assertEquals(InferenceSource.OFFLINE, fresh.uiState.inferenceSource)
            }
            assertEquals(storedValues, savedValues())
            assertEquals(1, requests.get())
            // Bounded check for an unexpected queued connection after all
            // recreations (no duplicate verification).
            socket.soTimeout = 250
            try {
                socket.accept().use { error("Unexpected request on provider recreation") }
            } catch (_: java.net.SocketTimeoutException) {
                // Expected: no other request.
            }
            evidence("explicit_edit_invalidates_memory_only_key_fresh_owner_loads_stored")
        } finally {
            try {
                inst.runOnMainSync {
                    val active = MainActivity.activeInstance
                    if (active != null && !active.isDestroyed) active.finish()
                }
                inst.waitForIdleSync()
            } finally {
                application.unregisterActivityLifecycleCallbacks(observer)
                socket.close()
                exchange.cancel(true)
                val restore = prefs.edit()
                originalValues.forEach { (name, value) ->
                    when (value) {
                        null -> restore.remove(name)
                        is String -> restore.putString(name, value)
                        is Boolean -> restore.putBoolean(name, value)
                        is Int -> restore.putInt(name, value)
                        else -> error("Unexpected stored preference type")
                    }
                }
                assertTrue(restore.commit())
            }
        }
    }

    // Read only the bounded HTTP/1.1 framing used by these synthetic requests.
    // Android and host HTTP stacks may choose either fixed-length or chunked bodies.
    @Suppress("DEPRECATION")
    private fun DataInputStream.readFixtureBody(headers: Map<String, String>): ByteArray {
        val limit = 65_536
        val lengthHeader = headers["content-length"]
        val encoding = headers["transfer-encoding"]
        if (encoding == null) {
            val length = lengthHeader?.toInt() ?: 0
            check(length in 0..limit)
            return ByteArray(length).also { readFully(it) }
        }
        check(encoding.equals("chunked", ignoreCase = true) && lengthHeader == null)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val line = checkNotNull(readLine()) { "Missing chunk framing" }
            val size = line.substringBefore(';').trim().toInt(16)
            check(size in 0..(limit - output.size()))
            if (size == 0) {
                // Trailers are not expected from the fixture client.
                check(readLine() == "") { "Unexpected chunk trailer" }
                return output.toByteArray()
            }
            val bytes = ByteArray(size)
            readFully(bytes)
            output.write(bytes)
            check(readLine() == "") { "Missing chunk terminator" }
        }
    }
}
