package com.silentexec.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.components.VoiceModeOverlay
import com.silentexec.android.ui.theme.SilentExecTheme
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Closed diagnostic vocabulary only; never emit real voice names, node dumps or text. */
private enum class CatalogIssue {
    OK, SEMANTICS_UNAVAILABLE, OWN_WINDOW, DIALOG_ROOT, TOUCH_TARGET, TOUCH_DISPATCH,
    FILTER_STATE, DISMISS, SUMMARY, RECHECK, COUNTS_LAYOUT, ZERO_NOTE, CHOOSER,
    RADIO_LABEL, RADIO_COUNT, RADIO_BOUNDS, VOICE_SELECTED, EMPTY_GROUP, CAP_LABEL,
    PAGE_LABEL, PAGE_EDGE, EXPECTED_PAGE, METADATA_COLLISION, ENGINE_UNAVAILABLE_LAYOUT,
    QUERY_STATE, SELECTION_STATE, METADATA_DRIFT, NO_UNSELECTED_REAL_CHOICE,
    AUTOMATION_UNAVAILABLE, ROOT_NULL, ROOT_FOREIGN, ROOT_INVALID_ID, ROOT_UNAVAILABLE,
    HOST_NOT_RESUMED, FOCUS_NOT_READY, OVERLAY_NOT_READY, WINDOW_UNSTABLE, OVERLAY_READY
}

/**
 * Conditional test-only component-host acceptance using actual Compose semantics
 * and touchscreen delivery. Selected radios are not required to have a platform
 * click action. No scrolling, model/voice installation or simulated metadata.
 */
class VoiceCatalogComposeActualUiTest {
    @get:Rule
    val compose = createEmptyComposeRule()
    @Test
    fun settingsReadinessAndBilingualOfflineCatalog() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments()
            .getString("voiceCatalogComposeActualFixture") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val packageName = context.packageName
        val connection = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        fun assertOfflineNoMic() {
            assertTrue("Active network during offline catalog fixture", connection.activeNetwork == null)
            assertTrue("Microphone permission must remain ungranted",
                context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("voice_catalog_actual", value)
        })
        assertOfflineNoMic()
        // The default UiAutomation is initialized once before the actual Activity
        // launches, so it can observe the window transition. Do not reconnect,
        // change service flags, or alter the device's accessibility settings.
        val automation = inst.uiAutomation ?: run {
            inst.sendStatus(2, Bundle().apply {
                putString("voice_catalog_diagnostic", "initial:AUTOMATION_UNAVAILABLE")
            })
            error("Catalog fixture initial:AUTOMATION_UNAVAILABLE")
        }
        withFixtureLocale(inst, "en") {
            AppSettings(context).onboardingReadinessShown = true
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val arabic = mutableStateOf(false)
            var transcriptDelivered = false
            var fixtureController: VoiceController? = null
            try {
                awaitUiFixtureOwner(inst, activity)
                inst.runOnMainSync {
                    val controller = VoiceController(activity, isArabicUi = { arabic.value },
                        onFinalTranscript = { transcriptDelivered = true })
                    fixtureController = controller
                    controller.state.isOverlayOpen = true
                    // Host the real production component in a real resumed activity.
                    // Never start recognition or alter installed engine metadata/selection.
                    activity.setContent {
                        SilentExecTheme(ThemeMode.DARK, arabic.value) {
                            Box(Modifier.fillMaxSize()) {
                                VoiceModeOverlay(controller, arabic.value) {
                                    controller.state.isOverlayOpen = false
                                }
                            }
                        }
                    }
                }
                val controller = checkNotNull(fixtureController)
                val fixtureDeadline = SystemClock.uptimeMillis() + 150_000L
                val minPx = (48f * activity.resources.displayMetrics.density).toInt()
                val textMinPx = (12f * activity.resources.displayMetrics.density).toInt()
                var modalWindowId: Int? = null
                var traceStage = "initial"
                fun <T> onMain(action: () -> T): T {
                    var value: Result<T>? = null
                    inst.runOnMainSync { value = runCatching(action) }
                    return checkNotNull(value).getOrThrow()
                }
                fun selectedName() = onMain { controller.state.selectedVoiceName }
                fun assertIdle() {
                    assertOfflineNoMic()
                    onMain {
                        assertEquals(VoicePhase.IDLE, controller.state.phase)
                        assertTrue(controller.state.liveTranscript.isEmpty())
                        assertTrue(!transcriptDelivered)
                    }
                }
                fun diagnostic(reason: CatalogIssue) = inst.sendStatus(2, Bundle().apply {
                    putString("voice_catalog_diagnostic", "$traceStage:${reason.name}")
                })
                fun fail(reason: CatalogIssue): Nothing {
                    diagnostic(reason)
                    error("Catalog fixture $traceStage:${reason.name}")
                }
                fun activeRoot(): Pair<CatalogIssue, Int?> {
                    // Use the same automation instance and no fallback to package-only,
                    // lifecycle-only, cached or unrelated window identity.
                    return try {
                        val root = automation.rootInActiveWindow
                        when {
                            root == null -> CatalogIssue.ROOT_NULL to null
                            root.packageName?.toString() != packageName -> CatalogIssue.ROOT_FOREIGN to null
                            root.windowId <= 0 -> CatalogIssue.ROOT_INVALID_ID to null
                            else -> CatalogIssue.OK to root.windowId
                        }
                    } catch (_: Throwable) { CatalogIssue.ROOT_UNAVAILABLE to null }
                }
                fun activeWindow(): Int? = activeRoot().second
                fun hostReadiness(): CatalogIssue = onMain {
                    if (activity.isDestroyed || activity.isFinishing ||
                        MainActivity.activeInstance !== activity ||
                        !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                        CatalogIssue.HOST_NOT_RESUMED
                    else if (!activity.window.decorView.isAttachedToWindow || !activity.hasWindowFocus())
                        CatalogIssue.FOCUS_NOT_READY
                    else CatalogIssue.OK
                }
                val dialog = isDialog()
                val inModal = hasAnyAncestor(dialog)
                val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
                fun nodes(matcher: SemanticsMatcher): List<SemanticsNode>? = try {
                    compose.onAllNodes(matcher, useUnmergedTree = false).fetchSemanticsNodes()
                } catch (_: Throwable) { null }
                fun unique(matcher: SemanticsMatcher): SemanticsNode? = nodes(matcher)?.singleOrNull()
                fun modalPresent(): Boolean = nodes(dialog)?.size == 1
                fun modalMatch(matcher: SemanticsMatcher) = inModal and matcher
                fun exactText(label: String) = hasText(label, substring = false, ignoreCase = false)
                fun exactControl(label: String, inDialog: Boolean = true, radioOnly: Boolean = false): SemanticsMatcher {
                    val named = exactText(label) or hasContentDescription(label, substring = false, ignoreCase = false)
                    val role = if (radioOnly) radio and named else
                        (hasClickAction() or SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)) and named
                    return if (inDialog) modalMatch(role) else role
                }
                fun enabled(node: SemanticsNode) = !node.config.contains(SemanticsProperties.Disabled)
                fun selected(node: SemanticsNode): Boolean? =
                    if (node.config.contains(SemanticsProperties.Selected))
                        node.config[SemanticsProperties.Selected] else null
                fun fullyDisplayed(node: SemanticsNode, minWidth: Int = 1, minHeight: Int = textMinPx): Boolean {
                    // SemanticsNode.size is the measured layout, while boundsInRoot and
                    // boundsInWindow clip to parent/window. Require the entire measured
                    // node, not merely its presence or partial display.
                    val size = node.size
                    val root = node.boundsInRoot
                    val window = node.boundsInWindow
                    return size.width >= minWidth && size.height >= minHeight &&
                        root.width >= size.width - 1f && root.height >= size.height - 1f &&
                        window.width >= size.width - 1f && window.height >= size.height - 1f &&
                        root.width > 0f && root.height > 0f && window.width > 0f && window.height > 0f
                }
                fun target(node: SemanticsNode) = fullyDisplayed(node, minPx, minPx)
                fun visible(label: String): Boolean =
                    unique(modalMatch(exactText(label)))?.let { fullyDisplayed(it) } == true
                fun control(label: String, radioOnly: Boolean = false): SemanticsNode? =
                    unique(exactControl(label, radioOnly = radioOnly))
                fun modalSnapshot(): List<SemanticsNode>? {
                    if (modalWindowId == null || activeWindow() != modalWindowId || !modalPresent()) return null
                    val all = nodes(inModal) ?: return null
                    return all.takeIf { it.isNotEmpty() && activeWindow() == modalWindowId }
                }
                fun textValues(node: SemanticsNode): List<String> =
                    if (node.config.contains(SemanticsProperties.Text))
                        node.config[SemanticsProperties.Text].map { it.text } else emptyList()
                fun descriptionValues(node: SemanticsNode): List<String> =
                    if (node.config.contains(SemanticsProperties.ContentDescription))
                        node.config[SemanticsProperties.ContentDescription] else emptyList()
                fun roleOf(node: SemanticsNode): Role? =
                    if (node.config.contains(SemanticsProperties.Role))
                        node.config[SemanticsProperties.Role] else null
                fun visible(all: List<SemanticsNode>, label: String): Boolean =
                    all.filter { label in textValues(it) }.singleOrNull()?.let { fullyDisplayed(it) } == true
                fun control(all: List<SemanticsNode>, label: String, radioOnly: Boolean = false): SemanticsNode? =
                    all.filter { label in textValues(it) || label in descriptionValues(it) }.filter {
                        if (radioOnly) roleOf(it) == Role.RadioButton
                        else it.config.contains(SemanticsActions.OnClick) || roleOf(it) == Role.Button
                    }.singleOrNull()

                fun waitGood(probe: () -> CatalogIssue) {
                    val deadline = minOf(fixtureDeadline, SystemClock.uptimeMillis() + 7_000L)
                    var reason = CatalogIssue.SEMANTICS_UNAVAILABLE
                    var stable = 0
                    while (SystemClock.uptimeMillis() < deadline) {
                        reason = try { probe() } catch (_: Throwable) { CatalogIssue.SEMANTICS_UNAVAILABLE }
                        stable = if (reason == CatalogIssue.OK) stable + 1 else 0
                        if (stable >= 2) return
                        SystemClock.sleep(100)
                    }
                    fail(reason)
                }
                fun modalReady(): CatalogIssue {
                    if (modalWindowId == null || activeWindow() != modalWindowId)
                        return CatalogIssue.OWN_WINDOW
                    if (!modalPresent()) return CatalogIssue.DIALOG_ROOT
                    return CatalogIssue.OK
                }
                fun tapControl(label: String, radioOnly: Boolean = false, inDialog: Boolean = true,
                    ownedOverlayWindow: Int? = null) {
                    assertIdle()
                    val matcher = exactControl(label, inDialog, radioOnly)
                    val expectedWindow = if (inDialog) modalWindowId ?: fail(CatalogIssue.OWN_WINDOW)
                        else ownedOverlayWindow ?: fail(CatalogIssue.OWN_WINDOW)
                    if (expectedWindow <= 0 || activeWindow() != expectedWindow)
                        fail(CatalogIssue.OWN_WINDOW)
                    waitGood {
                        val host = if (inDialog) CatalogIssue.OK else hostReadiness()
                        if (host != CatalogIssue.OK) host
                        else if (activeWindow() != expectedWindow || (inDialog && !modalPresent()))
                            CatalogIssue.OWN_WINDOW
                        else {
                            val node = unique(matcher)
                            if (node == null || !target(node) || !enabled(node) ||
                                (radioOnly && selected(node) != false)) CatalogIssue.TOUCH_TARGET
                            else CatalogIssue.OK
                        }
                    }
                    // Selected radio controls are observed as selected, not required
                    // to be clickable. Only an actual unselected option gets a touch.
                    val prior = unique(matcher) ?: fail(CatalogIssue.TOUCH_TARGET)
                    val priorBounds = prior.boundsInWindow
                    val current = unique(matcher) ?: fail(CatalogIssue.TOUCH_TARGET)
                    if ((!inDialog && hostReadiness() != CatalogIssue.OK) ||
                        activeWindow() != expectedWindow || !enabled(current) || !target(current) ||
                        current.id != prior.id || current.boundsInWindow != priorBounds ||
                        (radioOnly && selected(current) != false)) fail(CatalogIssue.TOUCH_TARGET)
                    try {
                        // Compose injects real pointer down/up to this node's own root.
                        // Never performClick(), performScrollTo(), semantics actions or broad coordinates.
                        compose.onNode(matcher, useUnmergedTree = false).performTouchInput { click(center) }
                    } catch (_: Throwable) { fail(CatalogIssue.TOUCH_DISPATCH) }
                    assertIdle()
                }
                fun tapFilter(label: String) {
                    waitGood {
                        if (modalReady() != CatalogIssue.OK) CatalogIssue.OWN_WINDOW
                        else if (control(label, true)?.let { target(it) && enabled(it) &&
                                selected(it) != null } != true) CatalogIssue.FILTER_STATE
                        else CatalogIssue.OK
                    }
                    val row = control(label, true) ?: fail(CatalogIssue.FILTER_STATE)
                    if (selected(row) == false) tapControl(label, radioOnly = true)
                    else if (selected(row) != true) fail(CatalogIssue.FILTER_STATE)
                    waitGood {
                        if (modalReady() == CatalogIssue.OK &&
                            control(label, true)?.let { selected(it) == true && target(it) } == true)
                            CatalogIssue.OK else CatalogIssue.FILTER_STATE
                    }
                }
                fun awaitOwnedOverlay(title: String): Int {
                    val deadline = minOf(fixtureDeadline, SystemClock.uptimeMillis() + 7_000L)
                    var previous: Int? = null
                    var consecutive = 0
                    var reason = CatalogIssue.ROOT_NULL
                    while (SystemClock.uptimeMillis() < deadline) {
                        assertIdle()
                        val host = hostReadiness()
                        val (beforeReason, before) = activeRoot()
                        if (beforeReason == CatalogIssue.ROOT_UNAVAILABLE) fail(beforeReason)
                        reason = if (host != CatalogIssue.OK) host else beforeReason
                        if (reason == CatalogIssue.OK && before != null) {
                            // Compose root readiness is necessary but not enough: lock
                            // the same positive own active window on both sides of the
                            // exact, fully displayed Settings control observation.
                            val noDialog = nodes(dialog)?.isEmpty() == true
                            val icon = unique(exactControl(title, inDialog = false))
                            val ready = noDialog && icon?.let { target(it) && enabled(it) } == true
                            val (afterReason, after) = activeRoot()
                            val afterHost = hostReadiness()
                            reason = when {
                                afterReason == CatalogIssue.ROOT_UNAVAILABLE -> afterReason
                                afterHost != CatalogIssue.OK -> afterHost
                                afterReason != CatalogIssue.OK -> afterReason
                                !ready -> CatalogIssue.OVERLAY_NOT_READY
                                after != before -> CatalogIssue.WINDOW_UNSTABLE
                                else -> CatalogIssue.OK
                            }
                            if (reason == CatalogIssue.ROOT_UNAVAILABLE) fail(reason)
                            if (reason == CatalogIssue.OK) {
                                consecutive = if (previous == before) consecutive + 1 else 1
                                previous = before
                                if (consecutive >= 2) {
                                    diagnostic(CatalogIssue.OVERLAY_READY)
                                    return before
                                }
                                reason = CatalogIssue.WINDOW_UNSTABLE
                            } else {
                                previous = null
                                consecutive = 0
                            }
                        } else {
                            previous = null
                            consecutive = 0
                        }
                        // Bounded observation polling only; no gesture or state mutation.
                        SystemClock.sleep(100L)
                    }
                    fail(reason)
                }
                fun openSheet(title: String) {
                    if (modalWindowId != null) fail(CatalogIssue.DIALOG_ROOT)
                    val old = awaitOwnedOverlay(title)
                    // The observed window is passed into the one physical tap, not
                    // reacquired from an unrelated window or substituted by package.
                    tapControl(title, inDialog = false, ownedOverlayWindow = old)
                    waitGood {
                        val now = activeWindow()
                        if (now == null || now == old) CatalogIssue.OWN_WINDOW
                        else if (!modalPresent() || !visible(title)) CatalogIssue.DIALOG_ROOT
                        else CatalogIssue.OK
                    }
                    modalWindowId = activeWindow() ?: fail(CatalogIssue.OWN_WINDOW)
                    if (modalWindowId == old || modalReady() != CatalogIssue.OK)
                        fail(CatalogIssue.OWN_WINDOW)
                }
                fun dismissSheet(title: String, recheck: String, header: String) {
                    waitGood {
                        if (modalReady() != CatalogIssue.OK) CatalogIssue.OWN_WINDOW
                        else if (!visible(title) || !visible(header) ||
                            control(recheck)?.let(::target) != true) CatalogIssue.SUMMARY
                        else CatalogIssue.OK
                    }
                    assertIdle()
                    if (activeWindow() != modalWindowId) fail(CatalogIssue.OWN_WINDOW)
                    inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    waitGood {
                        val gone = nodes(dialog)?.isEmpty() == true
                        val icon = unique(exactControl(title, inDialog = false))
                        if (gone && activeWindow() != null && activeWindow() != modalWindowId &&
                            icon?.let { enabled(it) && target(it) } == true) CatalogIssue.OK
                        else CatalogIssue.DISMISS
                    }
                    modalWindowId = null
                    assertIdle()
                }
                fun waitForReadiness(): com.silentexec.android.voice.LocalPlaybackSession.Readiness {
                    val deadline = minOf(fixtureDeadline, SystemClock.uptimeMillis() + 12_000L)
                    var current = onMain { controller.playbackReadiness }
                    while (current == com.silentexec.android.voice.LocalPlaybackSession.Readiness.INITIALIZING &&
                        SystemClock.uptimeMillis() < deadline) {
                        assertIdle()
                        SystemClock.sleep(100)
                        current = onMain { controller.playbackReadiness }
                    }
                    assertTrue("Engine never reached a conclusive state",
                        current == com.silentexec.android.voice.LocalPlaybackSession.Readiness.READY ||
                            current == com.silentexec.android.voice.LocalPlaybackSession.Readiness.FAILED)
                    return current
                }
                data class Metadata(val names: Map<String, List<String>>, val selected: String,
                    val catalogBasis: String = selected) {
                    fun choices(language: String): List<String> {
                        val all = names.getValue(language)
                        val firstEight = all.take(8)
                        return if (catalogBasis in all && catalogBasis !in firstEight)
                            firstEight.dropLast(1) + catalogBasis else firstEight
                    }
                    fun pages(language: String): List<List<String>> = choices(language).chunked(2)
                    fun selectedPage(language: String): Int =
                        choices(language).indexOf(selected).coerceAtLeast(0) / 2
                    fun initialLanguage(ar: Boolean): String {
                        val inArabic = selected in choices("ar")
                        val inEnglish = selected in choices("en")
                        return if (inArabic != inEnglish) {
                            if (inArabic) "ar" else "en"
                        } else if (ar) "ar" else "en"
                    }
                }
                fun metadata(): Metadata = onMain {
                    // A fresh independent real Android Voice metadata read, never the
                    // catalog result, pageAt, or a mocked/preset engine voice.
                    val real = controller.availableVoices()
                    val grouped = listOf("en", "ar").associateWith { language ->
                        real.filter { it.locale.language == language }.map { it.name }
                            .distinct().sorted()
                    }
                    Metadata(grouped, controller.state.selectedVoiceName)
                }
                var pendingActuallyVisible = false
                var selectedOnce: String? = null
                for (ar in listOf(false, true)) {
                    onMain { arabic.value = ar }
                    val lang = if (ar) "ar" else "en"
                    val title = if (ar) "إعدادات الصوت" else "Voice Settings"
                    val header = if (ar) "القراءة بصوت عالٍ (محليًا)" else "Read aloud (offline)"
                    val initializing = if (ar) "جارٍ تهيئة محرك قراءة النص."
                        else "Starting the text-to-speech engine."
                    val unavailable = if (ar)
                        "محرك قراءة النص غير متاح. تحقّق من إعدادات تحويل النص إلى كلام في الهاتف ثم أعد فتح التطبيق."
                        else "Text-to-speech is unavailable. Check phone text-to-speech settings, then reopen the app."
                    val queryFailure = if (ar)
                        "تعذّر التحقق من الأصوات المحلية. أعد التحقق أو راجع إعدادات تحويل النص إلى كلام في الهاتف."
                        else "Could not check offline voices. Recheck or review phone text-to-speech settings."
                    val zeroNote = if (ar)
                        "اللغات التي تعرض صفر أصوات تحتاج إلى حزمة أصوات دون اتصال. راجع إعدادات تحويل النص إلى كلام في الهاتف."
                        else "Languages with zero voices need an offline voice pack. Check phone text-to-speech settings."
                    val recheck = if (ar) "إعادة التحقق من أصوات القراءة المحلية" else "Recheck offline voices"
                    val choose = if (ar) "اختيار صوت القراءة" else "Choose a read-aloud voice"
                    val empty = if (ar) "لا توجد أصوات للاختيار في هذه اللغة."
                        else "No voices to choose in this language."
                    val prev = if (ar) "السابق" else "Previous voices"
                    val next = if (ar) "التالي" else "Next voices"
                    val filters = mapOf("en" to if (ar) "أصوات إنجليزية" else "English voices",
                        "ar" to if (ar) "أصوات عربية" else "Arabic voices")
                    fun countLabel(data: Metadata, language: String): String {
                        val count = data.names.getValue(language).size
                        val name = if (ar) { if (language == "ar") "العربية" else "الإنجليزية" }
                            else { if (language == "ar") "Arabic" else "English" }
                        return if (ar) "$name: $count أصوات محلية" else "$name: $count offline voices"
                    }
                    fun capLabel(data: Metadata, language: String): String {
                        val count = data.names.getValue(language).size
                        val shown = data.choices(language).size
                        return if (ar) "الخيارات المعروضة: $shown من أصل $count."
                            else "Available choices: $shown of $count."
                    }
                    fun pageLabel(index: Int, count: Int) = if (ar) "الصفحة ${index + 1} من $count"
                        else "Page ${index + 1} of $count"
                    fun commonSummary(all: List<SemanticsNode>, ready: Boolean): CatalogIssue {
                        if (!visible(all, title) || !visible(all, header)) return CatalogIssue.SUMMARY
                        val check = control(all, recheck) ?: return CatalogIssue.RECHECK
                        if (!target(check) || enabled(check) != ready) return CatalogIssue.RECHECK
                        return CatalogIssue.OK
                    }
                    fun countsVisibleTogether(all: List<SemanticsNode>, data: Metadata): CatalogIssue {
                        val common = commonSummary(all, true)
                        if (common != CatalogIssue.OK) return common
                        if (!visible(all, countLabel(data, "en")) || !visible(all, countLabel(data, "ar")))
                            return CatalogIssue.COUNTS_LAYOUT
                        if (visible(all, zeroNote) != data.names.values.any { it.isEmpty() })
                            return CatalogIssue.ZERO_NOTE
                        return CatalogIssue.OK
                    }
                    fun radioRows(all: List<SemanticsNode>): List<Pair<String, SemanticsNode>>? {
                        val rows = all.filter { roleOf(it) == Role.RadioButton }
                        return rows.map { row ->
                            // Actual merged Compose semantics: the role, Selected, and
                            // exact child text belong to the selectable row even when
                            // Android's bridge suppresses clickability on a selected radio.
                            if (!row.config.contains(SemanticsProperties.Text)) return null
                            val label = row.config[SemanticsProperties.Text].singleOrNull()?.text ?: return null
                            label to row
                        }.takeIf { it.map { pair -> pair.first }.distinct().size == it.size }
                    }
                    fun verifyPage(data: Metadata, language: String, index: Int) {
                        assertIdle()
                        if (data.selected != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                        val group = data.pages(language)
                        if ((if (group.isEmpty()) index == 0 else index in group.indices).not())
                            fail(CatalogIssue.EXPECTED_PAGE)
                        val expected = group.getOrNull(index).orEmpty()
                        if (data.names.values.flatten().any { it in filters.values })
                            fail(CatalogIssue.METADATA_COLLISION)
                        waitGood {
                            val all = modalSnapshot() ?: return@waitGood CatalogIssue.DIALOG_ROOT
                            val summary = countsVisibleTogether(all, data)
                            if (summary != CatalogIssue.OK) return@waitGood summary
                            if (!visible(all, choose)) return@waitGood CatalogIssue.CHOOSER
                            val rows = radioRows(all) ?: return@waitGood CatalogIssue.RADIO_LABEL
                            val byName = rows.toMap()
                            val names = rows.filter { it.first !in filters.values }
                                .sortedBy { it.second.boundsInRoot.top }.map { it.first }
                            if (rows.size != expected.size + 2) return@waitGood CatalogIssue.RADIO_COUNT
                            if (names != expected) return@waitGood CatalogIssue.RADIO_LABEL
                            if (rows.any { (_, node) -> !target(node) || !enabled(node) })
                                return@waitGood CatalogIssue.RADIO_BOUNDS
                            if (filters.any { (code, name) ->
                                    byName[name]?.let { selected(it) == (code == language) } != true })
                                return@waitGood CatalogIssue.FILTER_STATE
                            if (expected.any { name ->
                                    byName[name]?.let { selected(it) == (name == data.selected) } != true })
                                return@waitGood CatalogIssue.VOICE_SELECTED
                            if (visible(all, empty) != group.isEmpty()) return@waitGood CatalogIssue.EMPTY_GROUP
                            val cap = data.names.getValue(language).size > data.choices(language).size
                            if (visible(all, capLabel(data, language)) != cap) return@waitGood CatalogIssue.CAP_LABEL
                            val previous = control(all, prev)
                            val following = control(all, next)
                            if (group.size > 1) {
                                if (!visible(all, pageLabel(index, group.size))) return@waitGood CatalogIssue.PAGE_LABEL
                                if (previous?.let { target(it) && enabled(it) == (index > 0) } != true ||
                                    following?.let { target(it) && enabled(it) == (index < group.lastIndex) } != true)
                                    return@waitGood CatalogIssue.PAGE_EDGE
                            } else {
                                if (previous != null || following != null ||
                                    all.any { node -> textValues(node).any { it.startsWith(if (ar) "الصفحة " else "Page ") } }) return@waitGood CatalogIssue.PAGE_EDGE
                            }
                            CatalogIssue.OK
                        }
                        if (modalReady() != CatalogIssue.OK) fail(CatalogIssue.OWN_WINDOW)
                        if (data.selected != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                        assertIdle()
                    }
                    fun inspectStage(stage: String, ready: Boolean): Pair<String, Metadata?> {
                        traceStage = "$lang:$stage"
                        assertIdle()
                        if (!ready) {
                            waitGood {
                                val all = modalSnapshot() ?: return@waitGood CatalogIssue.DIALOG_ROOT
                                val common = commonSummary(all, false)
                                if (common != CatalogIssue.OK) common
                                else if (!visible(all, unavailable) || visible(all, choose) ||
                                    all.any { roleOf(it) == Role.RadioButton })
                                    CatalogIssue.ENGINE_UNAVAILABLE_LAYOUT else CatalogIssue.OK
                            }
                            mark("$lang:SUMMARY:$stage:ENGINE_UNAVAILABLE")
                            return "ENGINE_UNAVAILABLE" to null
                        }
                        val data = metadata()
                        waitGood {
                            val all = modalSnapshot() ?: return@waitGood CatalogIssue.DIALOG_ROOT
                            val common = commonSummary(all, true)
                            if (common != CatalogIssue.OK) common
                            else if (visible(all, queryFailure)) CatalogIssue.OK
                            else countsVisibleTogether(all, data)
                        }
                        val observed = modalSnapshot() ?: fail(CatalogIssue.DIALOG_ROOT)
                        if (visible(observed, queryFailure)) {
                            if (data.names.values.any { it.isNotEmpty() } ||
                                onMain { controller.queryOfflineVoiceCatalog() } !=
                                    com.silentexec.android.voice.LocalVoiceCatalog.QueryUnavailable ||
                                visible(observed, choose) || observed.any { roleOf(it) == Role.RadioButton })
                                fail(CatalogIssue.QUERY_STATE)
                            mark("$lang:SUMMARY:$stage:QUERY_UNAVAILABLE")
                            return "QUERY_UNAVAILABLE" to null
                        }
                        val summary = countsVisibleTogether(observed, data)
                        if (summary != CatalogIssue.OK) fail(summary)
                        // Separate staged evidence, emitted BEFORE exact page assertions.
                        mark("$lang:SUMMARY:$stage:COUNTS_VISIBLE")
                        val initial = data.initialLanguage(ar)
                        verifyPage(data, initial, data.selectedPage(initial))
                        return "COUNTS_MATCH" to data
                    }
                    traceStage = "$lang:OPEN"
                    openSheet(title)
                    if (visible(initializing) &&
                        onMain { controller.playbackReadiness } ==
                            com.silentexec.android.voice.LocalPlaybackSession.Readiness.INITIALIZING) {
                        pendingActuallyVisible = true
                    }
                    val ready = waitForReadiness() ==
                        com.silentexec.android.voice.LocalPlaybackSession.Readiness.READY
                    val (opened, firstData) = inspectStage("OPEN", ready)
                    selectedOnce?.let { if (it != selectedName()) fail(CatalogIssue.SELECTION_STATE) }
                    mark("$lang:OPEN:$opened")
                    var retained = selectedName()
                    var expectedData = firstData
                    var displayedData = firstData
                    if (firstData != null) {
                        // Explicitly click each real language filter, visit all pages in
                        // both directions, and require disabled end controls.
                        val initial = firstData.initialLanguage(ar)
                        val order = listOf(initial, if (initial == "en") "ar" else "en")
                        for (language in order) {
                            traceStage = "$lang:ALL_PAGES:$language"
                            tapFilter(filters.getValue(language))
                            var page = firstData.selectedPage(language)
                            verifyPage(firstData, language, page)
                            val last = firstData.pages(language).lastIndex.coerceAtLeast(0)
                            while (page > 0) {
                                tapControl(prev)
                                page--
                                verifyPage(firstData, language, page)
                            }
                            while (page < last) {
                                tapControl(next)
                                page++
                                verifyPage(firstData, language, page)
                            }
                            while (page > 0) {
                                tapControl(prev)
                                page--
                                verifyPage(firstData, language, page)
                            }
                        }
                        traceStage = "$lang:FILTER_RETURN"
                        tapFilter(filters.getValue(initial))
                        verifyPage(firstData, initial, firstData.selectedPage(initial))
                        fun evidence(language: String) = listOf(firstData.names.getValue(language).size,
                            firstData.choices(language).size, firstData.pages(language).size).joinToString(",")
                        mark("$lang:CHOICES:en=${evidence("en")};ar=${evidence("ar")}")
                        val nonempty = listOf("en", "ar").firstOrNull { firstData.choices(it).isNotEmpty() }
                        if (selectedOnce == null && nonempty != null) {
                            traceStage = "$lang:SELECT_ONE"
                            // Switch away first if necessary, to initialize the actual
                            // group page from the current selection. Choose a real visible
                            // name, preferably a different selection on the final page.
                            val other = if (nonempty == "en") "ar" else "en"
                            tapFilter(filters.getValue(other))
                            tapFilter(filters.getValue(nonempty))
                            var page = firstData.selectedPage(nonempty)
                            verifyPage(firstData, nonempty, page)
                            val choices = firstData.choices(nonempty)
                            val name = choices.lastOrNull { it != firstData.selected }
                                ?: fail(CatalogIssue.NO_UNSELECTED_REAL_CHOICE)
                            val wanted = choices.indexOf(name) / 2
                            while (page < wanted) { tapControl(next); page++; verifyPage(firstData, nonempty, page) }
                            while (page > wanted) { tapControl(prev); page--; verifyPage(firstData, nonempty, page) }
                            tapControl(name, radioOnly = true)
                            if (name != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                            selectedOnce = name
                            retained = name
                            val after = metadata()
                            if (firstData.names != after.names || name != after.selected) fail(CatalogIssue.METADATA_DRIFT)
                            // Selection updates the metadata choice, not the catalog\u0027s frozen
                            // option list. Only Recheck/reopen may rebuild the capped tail.
                            val displayed = firstData.copy(selected = name)
                            verifyPage(displayed, nonempty, page)
                            tapFilter(filters.getValue(other))
                            verifyPage(displayed, other, displayed.selectedPage(other))
                            tapFilter(filters.getValue(nonempty))
                            verifyPage(displayed, nonempty, displayed.selectedPage(nonempty))
                            displayedData = displayed
                            expectedData = after
                            mark("$lang:SELECTION:CLICKED_METADATA_ONLY")
                        } else {
                            if (selectedOnce != null && selectedOnce != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                            mark("$lang:SELECTION:" + if (nonempty == null) "NO_LOCAL_CHOICE" else "RETAINED")
                        }
                        // Deliberately leave the opposite language selected before
                        // Recheck. The actual data-derived selection/default page, not
                        // the old presentation filter, must be restored after a query.
                        val expected = checkNotNull(displayedData)
                        val chosenLanguage = expected.initialLanguage(ar)
                        val opposite = if (chosenLanguage == "en") "ar" else "en"
                        // Force a switch even when the previous page traversal ended
                        // in the opposite group; avoid carrying a manually browsed page.
                        tapFilter(filters.getValue(chosenLanguage))
                        tapFilter(filters.getValue(opposite))
                        verifyPage(expected, opposite, expected.selectedPage(opposite))
                    }
                    if (ready) {
                        traceStage = "$lang:RECHECK"
                        tapControl(recheck)
                        val (checked, after) = inspectStage("RECHECK", true)
                        assertEquals("Catalog outcome changed in locked offline fixture", opened, checked)
                        if (expectedData != after) fail(CatalogIssue.METADATA_DRIFT)
                        if (retained != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                        mark("$lang:RECHECK:$checked")
                    }
                    traceStage = "$lang:DISMISS"
                    dismissSheet(title, recheck, header)
                    traceStage = "$lang:REOPEN"
                    openSheet(title)
                    val (reopened, afterReopen) = inspectStage("REOPEN", ready)
                    assertEquals("Catalog outcome changed in locked offline fixture", opened, reopened)
                    if (expectedData != afterReopen) fail(CatalogIssue.METADATA_DRIFT)
                    if (retained != selectedName()) fail(CatalogIssue.SELECTION_STATE)
                    mark("$lang:REOPEN:$reopened")
                    dismissSheet(title, recheck, header)
                    assertIdle()
                    mark("$lang:DISMISSED_IDLE")
                }
                mark("pending_visible:" + pendingActuallyVisible.toString())
                assertIdle()
            } finally {
                inst.runOnMainSync {
                    fixtureController?.destroy()
                    activity.finish()
                }
            }
            assertOfflineNoMic()
            assertTrue(!transcriptDelivered)
            mark("DESTROYED_NO_MIC_ASR")
        }
    }
}

