package com.silentexec.android

import android.app.Activity
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.net.ConnectivityManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.DpRect
import androidx.core.app.ActivityOptionsCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ModelsSection
import com.silentexec.android.ui.ProviderFeedbackKind
import com.silentexec.android.ui.components.CompactNavigationBar
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.screens.ModelsProvidersScreen
import com.silentexec.android.ui.theme.SilentExecTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real Compose UI, synthetic model callbacks, no network or model files. */
class ModelsNavigationFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun separatedDestinationsPreserveDraftAndTransferControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val dark = args.getString("modelsTheme") == "dark"
        val shape = args.getString("modelsShape") ?: "default"
        val capture = args.getString("captureModelsEvidence") == "true"
        // Connect before activity launch, not lazily during the first screenshot.
        // This is the instrumentation-only observer, not the app's accessibility service.
        val automation = if (capture) inst.uiAutomation else null
        val savedAutomationFlags = automation?.let { checkNotNull(it.serviceInfo).flags }
        val activity = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        assertTrue(shape in setOf("default", "tall", "compact", "large"))
        val scale = args.getString("expectFontScale")?.toFloatOrNull()
        scale?.let { assertEquals(it, activity.resources.configuration.fontScale, 0.02f) }
        val state = AgentUiState().apply { activeTab = AgentTab.MODELS }
        fun evidence(ar: Boolean, stage: String) {
            if (!capture) return
            val pkg = inst.targetContext.packageName
            check(pkg == "com.silentexec.android.debug")
            check(stage in setOf("installed", "discover", "providers", "providers-failed", "providers-verified"))
            val statusCapture = stage == "providers-failed" || stage == "providers-verified"
            if (statusCapture) check(shape == "compact" || shape == "large")
            val ui = checkNotNull(automation) { "Evidence observer was not initialized" }
            val cm = checkNotNull(inst.targetContext.getSystemService(ConnectivityManager::class.java))
            val cohort = "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:$stage"
            data class CapturePin(val id: Int, val root: Rect, val window: Rect)
            // Only fixed observation categories are recorded; never dump a UI tree.
            val reasons = linkedMapOf<String, Int>()
            fun rejected(reason: String): CapturePin? {
                reasons[reason] = (reasons[reason] ?: 0) + 1
                return null
            }
            fun report(result: String) {
                inst.sendStatus(2, Bundle().apply {
                    putString("models_capture_admission", "$cohort:$result")
                    putString("models_capture_reasons", reasons.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none=0" })
                })
            }
            fun observe(): CapturePin? {
                check(cm.activeNetwork == null) { "Models evidence must remain offline" }
                check(compose.mainClock.autoAdvance) { "Models evidence requires an auto-advancing Compose clock" }
                // A real assertion may see Compose semantics before Android has
                // published the active accessibility window. Settle both each time.
                compose.waitForIdle()
                inst.waitForIdleSync()
                var focused = false
                inst.runOnMainSync {
                    check(MainActivity.activeInstance === activity && !activity.isDestroyed && !activity.isFinishing) {
                        "Models evidence lost its activity owner"
                    }
                    check(state.activeTab == AgentTab.MODELS && state.isArabic == ar && state.apiKey.isBlank()) {
                        "Models evidence lost its synthetic state"
                    }
                    if (statusCapture) {
                        check(state.modelsSection == ModelsSection.PROVIDERS && !state.isTestingConnection)
                        val expectedKind = if (stage == "providers-failed")
                            ProviderFeedbackKind.TEST_FAILED else ProviderFeedbackKind.TEST_PASSED
                        check(state.providerFeedbackKind == expectedKind)
                        check(state.canActivateProvider == (stage == "providers-verified"))
                        val expectedModel = if (ar) "fixture-ar" else "fixture-en"
                        check(state.apiModel == expectedModel)
                        check(!state.storedCloudVerified)
                    }
                    focused = activity.hasWindowFocus() && activity.window.decorView.isAttachedToWindow &&
                        activity.window.decorView.isShown
                }
                if (!focused) return rejected("activity_unfocused")
                // Re-prove the rendered destination without sending any input.
                when (stage) {
                    "installed" -> compose.onNodeWithText(if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models").assertIsDisplayed()
                    "discover" -> compose.onNodeWithText(if (ar) "بحث مباشر في Hugging Face (GGUF)" else "Search Hugging Face (GGUF)").assertIsDisplayed()
                    "providers" -> compose.onNodeWithTag("provider_picker").assertIsDisplayed()
                    "providers-failed", "providers-verified" -> {
                        // Capture the concise status after the explicit details
                        // dialog was closed; no additional tap or scroll.
                        check(compose.onAllNodesWithTag("provider_test_status").fetchSemanticsNodes().isEmpty())
                        check(compose.onAllNodesWithTag("provider_status_close").fetchSemanticsNodes().isEmpty())
                        val button = compose.onNodeWithTag("provider_status_details")
                            .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                        val area = button.getBoundsInRoot()
                        assertEquals(button.getUnclippedBoundsInRoot(), area)
                        assertTrue(area.right - area.left >= 48.dp && area.bottom - area.top >= 48.dp)
                        val label = if (stage == "providers-failed") {
                            if (ar) "فشل الاختبار" else "Test failed"
                        } else {
                            if (ar) "نجح الاختبار" else "Test passed"
                        }
                        compose.onNodeWithText(label).assertIsDisplayed()
                        compose.onNodeWithTag("provider_submit_footer").assertIsDisplayed()
                    }
                }
                val root = ui.rootInActiveWindow ?: return rejected("no_active_root")
                val id = root.windowId
                if (root.packageName?.toString() != pkg) return rejected("foreign_root")
                if (!root.refresh() || root.windowId != id || root.packageName?.toString() != pkg)
                    return rejected("root_identity")
                val rootBounds = Rect().also(root::getBoundsInScreen)
                if (rootBounds.isEmpty) return rejected("root_bounds")
                val window = ui.windows.singleOrNull { it.isActive }
                    ?: return rejected("active_window_not_unique")
                if (window.id != id || window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive)
                    return rejected("active_window_identity")
                val windowBounds = Rect().also(window::getBoundsInScreen)
                if (windowBounds.isEmpty || !windowBounds.contains(rootBounds))
                    return rejected("window_bounds")
                val windowRoot = window.root ?: return rejected("no_window_root")
                if (!windowRoot.refresh() || windowRoot.windowId != id ||
                    windowRoot.packageName?.toString() != pkg ||
                    Rect().also(windowRoot::getBoundsInScreen) != rootBounds)
                    return rejected("window_root_identity")
                return CapturePin(id, rootBounds, windowBounds)
            }
            // Bounded observation only. No additional navigation, gestures, or
            // screenshots are attempted while the active window settles.
            val deadline = SystemClock.uptimeMillis() + 10_000
            var previous: CapturePin? = null
            var pin: CapturePin? = null
            while (SystemClock.uptimeMillis() < deadline && pin == null) {
                val sample = observe()
                if (sample != null && sample == previous) pin = sample
                else if (sample != null && previous != null) rejected("window_moved")
                previous = sample
                if (pin == null) SystemClock.sleep(100)
            }
            if (pin == null || SystemClock.uptimeMillis() >= deadline) {
                report("timeout")
                error("No stable owned Models application window for $cohort: $reasons")
            }
            if (observe() != pin || SystemClock.uptimeMillis() >= deadline) {
                report("window_changed_before_capture")
                error("Models evidence window changed before capture for $cohort")
            }
            val bitmap = ui.takeScreenshot()
            if (bitmap == null) {
                report("screenshot_unavailable")
                error("Models screenshot unavailable for $cohort")
            }
            try {
                // Re-observe before writing a single byte. A transient foreign
                // or replaced window is not valid screenshot evidence.
                if (observe() != pin || SystemClock.uptimeMillis() >= deadline) {
                    report("window_changed_after_capture")
                    error("Models evidence window changed during capture for $cohort")
                }
                val name = "rc39-models-${if (ar) "ar" else "en"}-${if (dark) "dark" else "light"}-$shape-$stage.png"
                File(inst.targetContext.filesDir, name).outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                report("captured_owned_window")
            } finally { bitmap.recycle() }
        }
        val installed = ModelCardState(ModelReleaseItem("fixture", "installed-fixture.gguf", 4096, "https://example.invalid/installed", null), true, false)
        val available = ModelCardState(ModelReleaseItem("fixture", "available-fixture.gguf", 4096, "https://example.invalid/available", null), false, false)
        var activations = 0
        var downloads = 0
        var providerCalls = 0
        var pauses = 0
        var resumes = 0
        var cancels = 0
        var removals = 0
        var pickerLaunches = 0
        val selectedImports = mutableListOf<Uri>()
        var pickerResult: Uri? = null
        val syntheticImport = Uri.parse("content://fixture.invalid/model.gguf")
        // Exercise the real ActivityResultContracts.OpenDocument registration and
        // callback without opening another app or granting access to any real file.
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?
            ) {
                val intent = contract.createIntent(activity, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                assertTrue(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.contains("*/*") == true)
                pickerLaunches++
                val uri = pickerResult
                if (uri == null) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        fun updateTransfer(model: ModelCardState, status: DownloadStatus?) {
            val index = state.models.indexOf(model)
            check(index >= 0)
            assertEquals(available.release.filename, model.release.filename)
            state.models[index] = model.copy(status = status)
        }
        fun section(name: String) {
            if (compose.onAllNodesWithTag("models_section_picker").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("models_section_picker").assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput { click() }
            }
            compose.onNodeWithTag("models_section_$name").assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput { click() }
            assertEquals(ModelsSection.valueOf(name.uppercase(java.util.Locale.ROOT)), state.modelsSection)
            if (name != "providers") {
                for (tag in listOf("provider_submit_footer", "provider_test", "provider_activate", "provider_status_details")) {
                    assertTrue(compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
                }
            }
        }
        data class Frame(
            val token: android.os.IBinder, val visible: Rect, val decor: Rect, val originX: Int, val originY: Int,
            val ime: Insets, val imeVisible: Boolean, val bars: Insets
        )
        data class Geometry(val id: Int, val clipped: DpRect, val full: DpRect,
            val inWindow: androidx.compose.ui.geometry.Rect)
        data class Snapshot(val frame: Frame, val root: Geometry, val cells: List<Geometry>,
            val navTags: List<String>)
        // Read full and clipped bounds from the same SemanticsNode and the
        // same main-thread frame. The standard Compose assertions calculate
        // these from positionInRoot + size and boundsInRoot respectively.
        // Do not turn a stable bad layout into a pass by waiting for good geometry.
        fun footerPin(ar: Boolean, stage: String): Snapshot {
            check(stage in setOf("before_scroll", "after_scroll", "after_deep_scroll",
                "after_edit", "after_draft_return", "after_verified_return"))
            val tags = listOf("provider_submit_footer", "models_screen_list", "provider_activate", "provider_test",
                "models_section_picker", "provider_status_details")
            val navTags = listOf("silentexec_nav_agent", "silentexec_nav_chat", "silentexec_nav_models", "silentexec_nav_settings")
            val cohort = "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape"
            val reasons = linkedMapOf<String, Int>()
            fun reject(reason: String) {
                reasons[reason] = (reasons[reason] ?: 0) + 1
            }
            fun report(outcome: String, sample: Snapshot?) {
                inst.sendStatus(2, Bundle().apply {
                    putString("models_footer_phase", "$cohort:$stage:$outcome")
                    if (stage == "after_draft_return") putString("models_footer_return", "$cohort:$outcome")
                    putString("models_footer_phase_reasons", reasons.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none=0" })
                    if (sample != null) {
                        putString("models_footer_phase_frame", "$cohort:$stage:visible=${sample.frame.visible},decor=${sample.frame.decor},imeVisible=${sample.frame.imeVisible},ime=${sample.frame.ime},bars=${sample.frame.bars},navCount=${sample.navTags.size}")
                        putString("models_footer_phase_geometry", "$cohort:$stage:" + sample.cells.mapIndexed { index, cell ->
                            "${tags[index]}:clipped=${cell.clipped},full=${cell.full}"
                        }.joinToString(";"))
                    }
                })
            }
            fun frame(): Frame? {
                check(MainActivity.activeInstance === activity && !activity.isDestroyed && !activity.isFinishing)
                check(state.activeTab == AgentTab.MODELS && state.isArabic == ar && state.apiKey.isBlank())
                val decor = activity.window.decorView
                val insets = ViewCompat.getRootWindowInsets(decor) ?: run { reject("insets_unknown"); return null }
                if (!activity.hasWindowFocus() || !decor.isAttachedToWindow || !decor.isShown ||
                    decor.isLayoutRequested) { reject("owner_frame_not_ready"); return null }
                val imeType = WindowInsetsCompat.Type.ime()
                val ime = insets.getInsets(imeType)
                val visible = insets.isVisible(imeType)
                if (visible != (ime.bottom > 0)) { reject("ime_visibility_incoherent"); return null }
                val screen = IntArray(2).also(decor::getLocationOnScreen)
                val window = IntArray(2).also(decor::getLocationInWindow)
                val frame = Rect().also(decor::getWindowVisibleDisplayFrame)
                val area = Rect(screen[0], screen[1], screen[0] + decor.width, screen[1] + decor.height)
                val token = decor.windowToken ?: run { reject("window_token_missing"); return null }
                if (frame.isEmpty || area.isEmpty || !Rect.intersects(frame, area)) { reject("empty_frame"); return null }
                return Frame(token, frame, area, screen[0] - window[0], screen[1] - window[1],
                    ime, visible, insets.getInsets(WindowInsetsCompat.Type.systemBars()))
            }
            fun geometry(node: SemanticsNode, kind: String): Geometry? {
                if (!node.layoutInfo.isAttached || !node.layoutInfo.isPlaced) {
                    reject("${kind}_layout_detached_or_unplaced")
                    return null
                }
                val clipped = node.boundsInRoot
                val origin = node.positionInRoot
                val size = node.size
                val window = node.boundsInWindow
                val full = androidx.compose.ui.geometry.Rect(origin.x, origin.y,
                    origin.x + size.width, origin.y + size.height)
                if (listOf(clipped, full, window).any { rect ->
                    listOf(rect.left, rect.top, rect.right, rect.bottom).any { !it.isFinite() || kotlin.math.abs(it) > 1_000_000f }
                }) { reject("${kind}_invalid_geometry"); return null }
                val density = node.layoutInfo.density
                if (!density.density.isFinite() || density.density <= 0f) {
                    reject("${kind}_invalid_density"); return null
                }
                fun dp(rect: androidx.compose.ui.geometry.Rect): DpRect = with(density) {
                    DpRect(rect.left.toDp(), rect.top.toDp(), rect.right.toDp(), rect.bottom.toDp())
                }
                return Geometry(node.id, dp(clipped), dp(full), window)
            }
            fun observe(): Snapshot? {
                check(compose.mainClock.autoAdvance)
                compose.waitForIdle()
                inst.waitForIdleSync()
                val root = compose.onRoot().fetchSemanticsNode()
                var sample: Snapshot? = null
                inst.runOnMainSync {
                    val before = frame() ?: return@runOnMainSync
                    if (!root.isRoot) { reject("compose_root_changed"); return@runOnMainSync }
                    val rootGeometry = geometry(root, "root") ?: return@runOnMainSync
                    val queue = ArrayDeque<SemanticsNode>()
                    queue.add(root)
                    val found = linkedMapOf<String, SemanticsNode>()
                    val navigation = mutableListOf<String>()
                    var scanned = 0
                    while (queue.isNotEmpty()) {
                        if (++scanned > 512) { reject("tree_bound"); return@runOnMainSync }
                        val node = queue.removeFirst()
                        val tag = node.config.getOrNull(SemanticsProperties.TestTag)
                        if (tag != null && tag in tags && found.put(tag, node) != null) {
                            reject("duplicate_geometry_target"); return@runOnMainSync
                        }
                        if (tag != null && tag in navTags) navigation.add(tag)
                        val children = node.children
                        if (children.size > 512 - scanned - queue.size) {
                            reject("tree_bound"); return@runOnMainSync
                        }
                        queue.addAll(children)
                    }
                    if (found.size != tags.size) {
                        tags.filterNot(found::containsKey).forEach { reject("${it}_missing") }
                        return@runOnMainSync
                    }
                    val cells = tags.map { geometry(checkNotNull(found[it]), it) ?: return@runOnMainSync }
                    if (frame() != before) { reject("frame_changed_during_observation"); return@runOnMainSync }
                    sample = Snapshot(before, rootGeometry, cells, navigation.sorted())
                }
                return sample
            }
            fun failure(sample: Snapshot): String? {
                // Mirror and assert the production IME rule against actual,
                // stable Android insets; this is evidence, not a keyboard override.
                val expectedNav = if (sample.frame.ime.bottom > 0) emptyList<String>() else navTags
                if (sample.navTags != expectedNav) return "navigation_ime_parity"
                val (footer, form, activate, test) = sample.cells
                val area = footer.clipped
                if (footer.full != area) return "footer_clipped"
                if (form.clipped.right - form.clipped.left <= 0.dp ||
                    form.clipped.bottom - form.clipped.top <= 0.dp) return "form_empty"
                if (form.clipped.bottom > area.top) return "form_footer_overlap"
                for ((index, cell) in listOf(activate, test).withIndex()) {
                    val bounds = cell.clipped
                    if (cell.full != bounds) return if (index == 0) "activate_clipped" else "test_clipped"
                    if (bounds.right - bounds.left < 48.dp || bounds.bottom - bounds.top < 48.dp)
                        return "target_below_48dp"
                    if (bounds.left < area.left || bounds.top < area.top ||
                        bounds.right > area.right || bounds.bottom > area.bottom) return "target_outside_footer"
                }
                if (!(activate.clipped.right <= test.clipped.left || test.clipped.right <= activate.clipped.left))
                    return "targets_overlap"
                val selector = sample.cells[4]
                val status = sample.cells[5]
                for (cell in listOf(selector, status)) {
                    val bounds = cell.clipped
                    if (cell.full != bounds) return "header_target_clipped"
                    if (bounds.right - bounds.left < 48.dp || bounds.bottom - bounds.top < 48.dp)
                        return "header_target_below_48dp"
                    if (bounds.bottom > form.clipped.top) return "header_form_overlap"
                }
                if (!(selector.clipped.right <= status.clipped.left || status.clipped.right <= selector.clipped.left))
                    return "header_targets_overlap"
                return null
            }
            val deadline = SystemClock.uptimeMillis() + 8_000
            var stable: Snapshot? = null
            var stableSince = 0L
            var samples = 0
            var selected: Snapshot? = null
            var last: Snapshot? = null
            while (SystemClock.uptimeMillis() < deadline && selected == null) {
                val current = observe()
                val now = SystemClock.uptimeMillis()
                if (current != null) last = current
                if (current == null || current != stable) {
                    if (current != null && stable != null) reject("frame_or_geometry_moved")
                    stable = current
                    stableSince = now
                    samples = if (current == null) 0 else 1
                } else samples++
                if (current != null && samples >= 2 && now - stableSince >= 400 &&
                    now < deadline) selected = current
                if (selected == null) SystemClock.sleep(100)
            }
            if (selected == null) {
                report("no_stable_coherent_geometry", last)
                error("No stable coherent Models footer for $cohort:$stage")
            }
            // Evaluate the first stable snapshot, even when it is bad. No
            // navigation, keyboard control, extra touch, or retry can change it.
            val invalidReason = failure(selected)
            if (invalidReason != null) {
                report("stable_invalid_$invalidReason", selected)
                error("Stable Models footer failed $invalidReason for $cohort:$stage")
            }
            try {
                for (tag in listOf("provider_submit_footer", "provider_activate", "provider_test",
                    "models_section_picker", "provider_status_details"))
                    compose.onNodeWithTag(tag).assertIsDisplayed()
            } catch (failure: AssertionError) {
                report("display_assertion_failed", selected)
                throw failure
            }
            if (observe() != selected || SystemClock.uptimeMillis() >= deadline) {
                report("geometry_changed_after_display_assertion", selected)
                error("Models footer changed after exact display assertions for $cohort:$stage")
            }
            report("full_stable_targets_verified", selected)
            return selected
        }
        fun assertStationaryFooter(before: Snapshot, after: Snapshot, message: String) {
            // A scroll-only operation must not mutate IME/window geometry.
            // Fail, rather than comparing footer coordinates across different frames.
            assertTrue("$message: frame changed", before.frame == after.frame)
            assertEquals("$message: Compose root changed", before.root, after.root)
            assertEquals(message, before.cells[0], after.cells[0])
        }
        fun assertStatusDetails(ar: Boolean, label: String, message: String) {
            val button = compose.onNodeWithTag("provider_status_details")
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            compose.onNodeWithText(label).assertIsDisplayed()
            val description = if (ar) "حالة المزود: $label. عرض التفاصيل"
                else "Provider status: $label. Show details"
            compose.onNodeWithContentDescription(description).assertIsDisplayed()
            assertTrue(compose.onAllNodesWithTag("provider_test_status").fetchSemanticsNodes().isEmpty())
            val revisions = state.providerDraftRevision to state.providerDiscoveryRevision
            val calls = providerCalls
            button.performTouchInput { click() }
            compose.onNodeWithTag("provider_test_status").assertIsDisplayed()
            compose.onNodeWithText(message).assertIsDisplayed()
            val close = compose.onNodeWithTag("provider_status_close")
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val closeBounds = close.getBoundsInRoot()
            assertEquals(close.getUnclippedBoundsInRoot(), closeBounds)
            assertTrue(closeBounds.right - closeBounds.left >= 48.dp && closeBounds.bottom - closeBounds.top >= 48.dp)
            close.performTouchInput { click() }
            compose.waitForIdle()
            assertTrue(compose.onAllNodesWithTag("provider_test_status").fetchSemanticsNodes().isEmpty())
            assertEquals(revisions, state.providerDraftRevision to state.providerDiscoveryRevision)
            assertEquals(calls, providerCalls)
        }
        // Pure synthetic feedback setup; real pending/404/SSE HTTP evidence
        // is in ProviderActivationUiTest, not this navigation matrix.
        fun syntheticStatusCycle(ar: Boolean) {
            val pending = if (ar) "حد إخراج اختباري: 4096 رمز." else "Synthetic output limit: 4096 tokens."
            val failed = if (ar) "فشل اصطناعي. حد الإخراج: 4096 رمز." else "Synthetic failure. Output limit: 4096 tokens."
            val passed = if (ar) "نجاح اصطناعي. حد الإخراج: 4096 رمز." else "Synthetic success. Output limit: 4096 tokens."
            lateinit var ticket: AgentUiState.ProviderTestTicket
            inst.runOnMainSync {
                ticket = checkNotNull(state.beginProviderTest())
                state.setProviderFeedback(ProviderFeedbackKind.TESTING, pending)
            }
            compose.onNodeWithTag("provider_test").assertIsNotEnabled()
            compose.onNodeWithTag("provider_activate").assertIsNotEnabled()
            assertStatusDetails(ar, if (ar) "جارٍ الاختبار" else "Testing…", pending)
            inst.runOnMainSync {
                assertTrue(state.completeProviderTest(ticket, success = false))
                state.setProviderFeedback(ProviderFeedbackKind.TEST_FAILED, failed)
            }
            compose.onNodeWithTag("provider_activate").assertIsNotEnabled()
            assertStatusDetails(ar, if (ar) "فشل الاختبار" else "Test failed", failed)
            if (shape == "compact" || shape == "large") evidence(ar, "providers-failed")
            inst.runOnMainSync {
                val success = checkNotNull(state.beginProviderTest())
                assertTrue(state.completeProviderTest(success, success = true))
                state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, passed)
            }
            compose.onNodeWithTag("provider_activate").assertIsEnabled().assertHasClickAction()
            assertStatusDetails(ar, if (ar) "نجح الاختبار" else "Test passed", passed)
            if (shape == "compact" || shape == "large") evidence(ar, "providers-verified")
            assertEquals(0, providerCalls)
            inst.sendStatus(2, Bundle().apply {
                putString("models_feedback_fixture", "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:synthetic-pending-failed-passed-details")
            })
        }
        fun row(name: String) = compose.onNodeWithTag("models_screen_list").performScrollToKey(name)
        try {
            if (automation != null) {
                automation.serviceInfo = automation.serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
            }
            inst.runOnMainSync {
                state.models.addAll(listOf(installed, available))
                activity.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                        SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, state.isArabic) {
                            // Exact production MainActivity Scaffold rule: navigation
                            // is not composed while the IME bottom inset is positive.
                            val density = LocalDensity.current
                            val typing = WindowInsets.ime.getBottom(density) > 0
                            Scaffold(
                                modifier = Modifier.imePadding(),
                                bottomBar = {
                                    if (!typing) CompactNavigationBar(activeTab = AgentTab.MODELS, isArabic = state.isArabic, onSelect = {})
                                }
                            ) { innerPadding ->
                            ModelsProvidersScreen(
                                modifier = Modifier.padding(innerPadding),
                                state = state,
                                onSelectPreset = {},
                                onSaveCloudConfig = { providerCalls++ },
                                onTestConnection = { providerCalls++ },
                                onRefreshModels = {},
                                onDownloadModel = { model -> downloads++; updateTransfer(model, DownloadStatus.DOWNLOADING) },
                                onPauseModel = { model -> pauses++; updateTransfer(model, DownloadStatus.PAUSED) },
                                onResumeModel = { model -> resumes++; updateTransfer(model, DownloadStatus.DOWNLOADING) },
                                onCancelModel = { model -> cancels++; updateTransfer(model, null) },
                                onActivateModel = { model ->
                                    assertEquals(installed.release.filename, model.release.filename)
                                    activations++
                                },
                                onDeleteModel = { model ->
                                    assertEquals(installed.release.filename, model.release.filename)
                                    removals++
                                    assertTrue(state.models.remove(model))
                                },
                                onImportLocalModel = { selectedImports.add(it) }
                            )
                            }
                        }
                    }
                }
            }
            for (ar in listOf(false, true)) {
                inst.runOnMainSync {
                    state.isArabic = ar
                    state.models.clear()
                    state.models.addAll(listOf(installed, available))
                    state.apiModel = "fixture-${if (ar) "ar" else "en"}"
                }
                val startDownloads = downloads
                val startActivations = activations
                val startPauses = pauses
                val startResumes = resumes
                val startCancels = cancels
                val startRemovals = removals
                val startPickerLaunches = pickerLaunches
                val startImports = selectedImports.size
                section("installed")
                compose.onNodeWithTag("models_screen_list").performScrollToIndex(0)
                compose.onNodeWithText(if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models").assertIsDisplayed()
                evidence(ar, "installed")
                row(installed.release.filename)
                compose.onNodeWithTag("models_activate_${installed.release.filename}").performScrollTo().performClick()
                assertEquals(startActivations + 1, activations)
                assertTrue(compose.onAllNodesWithTag("provider_picker").fetchSemanticsNodes().isEmpty())

                // Cancel and then explicitly select a synthetic URI via the actual
                // import control; cancellation may not trigger the app callback.
                val importLabel = if (ar) "استيراد نموذج من الجهاز (.gguf / .litertlm)"
                    else "Local File Import (.gguf / .litertlm)"
                inst.runOnMainSync { pickerResult = null }
                compose.onNodeWithTag("models_screen_list").performScrollToIndex(0)
                compose.onNodeWithText(importLabel).performScrollTo().performClick()
                compose.waitForIdle()
                assertEquals(startPickerLaunches + 1, pickerLaunches)
                assertEquals(startImports, selectedImports.size)
                inst.runOnMainSync { pickerResult = syntheticImport }
                compose.onNodeWithText(importLabel).performScrollTo().performClick()
                compose.waitForIdle()
                assertEquals(startPickerLaunches + 2, pickerLaunches)
                assertEquals(startImports + 1, selectedImports.size)
                assertEquals(syntheticImport, selectedImports.last())

                val deleteLabel = if (ar) "حذف النموذج: ${installed.release.filename}" else "Delete model: ${installed.release.filename}"
                val deleteTitle = if (ar) "حذف النموذج من الجهاز؟" else "Remove model from this device?"
                row(installed.release.filename)
                compose.onNodeWithContentDescription(deleteLabel).performScrollTo().performClick()
                compose.onNodeWithText(deleteTitle).assertIsDisplayed()
                assertEquals(startRemovals, removals)
                compose.onNodeWithText(if (ar) "إلغاء" else "Cancel").performClick()
                assertEquals(startRemovals, removals)
                compose.onNodeWithContentDescription(deleteLabel).performScrollTo().performClick()
                compose.onNodeWithText(deleteTitle).assertIsDisplayed()
                compose.onNodeWithText(if (ar) "حذف النموذج" else "Remove model").performClick()
                compose.waitForIdle()
                assertEquals(startRemovals + 1, removals)
                assertTrue(state.models.none { it.release.filename == installed.release.filename })
                section("discover")
                compose.onNodeWithTag("models_screen_list").performScrollToKey("hf_discovery")
                compose.onNodeWithText(if (ar) "بحث مباشر في Hugging Face (GGUF)" else "Search Hugging Face (GGUF)").assertIsDisplayed()
                evidence(ar, "discover")
                row(available.release.filename)
                compose.onNodeWithTag("models_download_${available.release.filename}").performScrollTo().performClick()
                assertEquals(startDownloads + 1, downloads)
                section("installed")
                row(available.release.filename)
                compose.onNodeWithTag("models_item_${available.release.filename}").assertIsDisplayed()
                compose.onNodeWithText(if (ar) "إيقاف" else "Pause").performScrollTo().performClick()
                assertEquals(startPauses + 1, pauses)
                compose.onNodeWithText(if (ar) "استئناف" else "Resume").performScrollTo().performClick()
                assertEquals(startResumes + 1, resumes)
                compose.onNodeWithText(if (ar) "إلغاء" else "Cancel").performScrollTo().performClick()
                assertEquals(startCancels + 1, cancels)
                section("discover")
                row(available.release.filename)
                compose.onNodeWithTag("models_download_${available.release.filename}").performScrollTo().assertIsEnabled()
                section("providers")
                val fixedFooter = footerPin(ar, "before_scroll")
                compose.onNodeWithTag("models_screen_list").performScrollToKey("cloud_provider")
                compose.onNodeWithTag("provider_picker").performScrollTo().assertIsDisplayed()
                assertStationaryFooter(fixedFooter, footerPin(ar, "after_scroll"), "Form scroll moved the fixed footer")
                evidence(ar, "providers")
                // Test the same pinned geometry at the deeper model field
                // before editing; no focus, IME dismissal or state shortcut.
                val modelField = compose.onNodeWithTag("provider_model_id").performScrollTo().assertIsDisplayed()
                assertStationaryFooter(fixedFooter, footerPin(ar, "after_deep_scroll"), "Deep model-field scroll moved the fixed footer")
                inst.sendStatus(2, Bundle().apply {
                    putString("models_footer_fixture", "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:full-targets-stable-after-form-scroll")
                })
                syntheticStatusCycle(ar)
                modelField.performTextReplacement("fixture-edited")
                footerPin(ar, "after_edit")
                compose.onNodeWithText(if (ar) "لم يُختبر" else "Not tested").assertIsDisplayed()
                assertNull(state.connectionTestMessage)
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsNotEnabled()
                val revision = state.providerDraftRevision
                val discoveryRevision = state.providerDiscoveryRevision
                section("discover")
                section("providers")
                footerPin(ar, "after_draft_return")
                compose.onNodeWithTag("provider_model_id").performScrollTo()
                assertEquals("fixture-edited", state.apiModel)
                assertEquals(revision, state.providerDraftRevision)
                assertEquals(discoveryRevision, state.providerDiscoveryRevision)
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsNotEnabled()
                assertEquals(0, providerCalls)

                // Verify navigation preserves a previously verified UI draft.
                // Synthetic test ticket is NOT a durable credential receipt and
                // is not independent evidence of API success. Real HTTP acceptance
                // remains in ProviderActivationUiTest.
                inst.runOnMainSync {
                    val ticket = checkNotNull(state.beginProviderTest())
                    assertTrue(state.completeProviderTest(ticket, success = true))
                    state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, "synthetic verified UI state")
                }
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                section("installed")
                section("discover")
                section("providers")
                footerPin(ar, "after_verified_return")
                compose.onNodeWithTag("provider_model_id").performScrollTo()
                assertEquals("fixture-edited", state.apiModel)
                assertEquals(revision, state.providerDraftRevision)
                assertEquals(discoveryRevision, state.providerDiscoveryRevision)
                assertEquals("synthetic verified UI state", state.connectionTestMessage)
                assertEquals(ProviderFeedbackKind.TEST_PASSED, state.providerFeedbackKind)
                compose.onNodeWithText(if (ar) "نجح الاختبار" else "Test passed").assertIsDisplayed()
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                assertEquals(0, providerCalls)
                inst.sendStatus(2, Bundle().apply {
                    putString("models_navigation_fixture", "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:synthetic-callbacks-verified")
                })
            }
        } finally {
            try {
                inst.runOnMainSync { activity.finish() }
            } finally {
                if (automation != null && savedAutomationFlags != null) {
                    automation.serviceInfo = automation.serviceInfo.apply { flags = savedAutomationFlags }
                }
            }
        }
    }
}
