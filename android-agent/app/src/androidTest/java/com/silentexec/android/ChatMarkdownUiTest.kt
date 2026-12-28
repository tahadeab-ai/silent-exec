package com.silentexec.android

import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachment
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.components.VoiceModeOverlay
import com.silentexec.android.ui.theme.SilentExecTheme
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOverlayUiTest {
    @Test
    fun voiceOverlayKeepsControlsVisibleWithLongTranscript() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val transcript = "Synthetic voice transcript. ".repeat(80)
        withFixtureLocale(inst, "en") {
            AppSettings(context).onboardingReadinessShown = true
            Log.i("VoiceOverlayFixture", "launch")
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            val arabic = mutableStateOf(false)
            val closed = mutableStateOf(false)
            var fixtureController: VoiceController? = null
            try {
                awaitUiFixtureOwner(inst, activity)
                inst.runOnMainSync {
                    assertEquals("en", activity.resources.configuration.locales[0].language)
                    // No microphone or speech playback: exercise only overlay layout and actions.
                    val controller = VoiceController(activity) { error("Unexpected voice transcript") }
                    fixtureController = controller
                    controller.state.recognitionAvailability = LocalRecognitionAvailability.AVAILABLE
                    controller.state.phase = VoicePhase.LISTENING
                    controller.state.liveTranscript = transcript
                    activity.setContent {
                        if (!closed.value) {
                            SilentExecTheme(ThemeMode.DARK, arabic.value) {
                                Box(Modifier.fillMaxWidth().height(400.dp)) {
                                    VoiceModeOverlay(controller, arabic.value) { closed.value = true }
                                }
                            }
                        }
                    }
                }
                val minPx = 48 * activity.resources.displayMetrics.density
                fun action(label: String): AccessibilityNodeInfo {
                    // The redesigned fixed Stop button exposes visible text; the
                    // central and close icons expose content descriptions.
                    val named = awaitText(inst, context.packageName, label, waitForIdle = false, exactLabel = true)
                    val target = generateSequence(named) { it.parent }.firstOrNull {
                        it.packageName?.toString() == context.packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
                    } ?: error("No enabled visible voice action: $label")
                    val bounds = Rect().also(target::getBoundsInScreen)
                    assertTrue("Voice action $label must be reachable at 48dp: $bounds",
                        bounds.width() >= minPx - 1 && bounds.height() >= minPx - 1)
                    return target
                }
                Log.i("VoiceOverlayFixture", "find EN actions")
                action("Finish recording")
                action("Stop")
                action("Close")
                awaitText(inst, context.packageName, "Synthetic voice transcript.", waitForIdle = false)
                Log.i("VoiceOverlayFixture", "find AR actions")
                inst.runOnMainSync { arabic.value = true }
                val central = action("أنهِ التسجيل")
                val closeBounds = Rect().also(action("إغلاق")::getBoundsInScreen)
                val stopBounds = Rect().also(action("إيقاف")::getBoundsInScreen)
                // Inspect the same clickable semantics node before/after scroll.
                // A raw content-description icon may have smaller bounds than its
                // parent button, so comparing those two different nodes is invalid.
                fun visibleNodes(): List<AccessibilityNodeInfo> {
                    val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
                    if (root.packageName?.toString() != context.packageName) return emptyList()
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    val result = mutableListOf<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty() && result.size < 512) {
                        val node = queue.removeFirst()
                        if (node.packageName?.toString() == context.packageName && node.isVisibleToUser) result += node
                        for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
                    }
                    return result
                }
                fun findActionNow(label: String): AccessibilityNodeInfo? =
                    visibleNodes().asSequence().filter {
                        it.text?.toString() == label || it.contentDescription?.toString() == label
                    }.mapNotNull { named ->
                        generateSequence(named) { it.parent }.firstOrNull {
                            it.packageName?.toString() == context.packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
                        }
                    }.firstOrNull()
                val voiceBodyTop = closeBounds.bottom + 8
                val voiceBodyBottom = stopBounds.top - 8
                assertTrue("Voice body viewport too small to scroll", voiceBodyBottom - voiceBodyTop >= minPx)
                fun scrollAction(forward: Boolean): Pair<Int, AccessibilityNodeInfo?> {
                    val actionId = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    val node = visibleNodes().filter {
                        if (!it.isScrollable || it.actionList.none { a -> a.id == actionId }) false
                        else {
                            val r = Rect().also(it::getBoundsInScreen)
                            r.width() >= minPx && r.bottom > voiceBodyTop && r.top < voiceBodyBottom
                        }
                    }.maxByOrNull { node ->
                        val r = Rect().also(node::getBoundsInScreen)
                        minOf(r.bottom, voiceBodyBottom) - maxOf(r.top, voiceBodyTop)
                    }
                    return actionId to node
                }
                fun swipeBody(forward: Boolean) {
                    // Explicit touchscreen motion inside the actual body, strictly
                    // between the pinned controls. Never click a voice button.
                    val viewport = scrollAction(forward).second?.let { Rect().also(it::getBoundsInScreen) }
                    val left = viewport?.left ?: stopBounds.left
                    val right = viewport?.right ?: stopBounds.right
                    val top = maxOf(voiceBodyTop, (viewport?.top ?: voiceBodyTop) + 4)
                    val bottom = minOf(voiceBodyBottom, (viewport?.bottom ?: voiceBodyBottom) - 4)
                    assertTrue("Voice body swipe viewport too small", bottom - top >= minPx)
                    val x = left + (right - left) * 0.28f
                    val start = if (forward) bottom.toFloat() else top.toFloat()
                    val end = if (forward) top.toFloat() else bottom.toFloat()
                    val down = SystemClock.uptimeMillis()
                    fun motion(kind: Int, y: Float) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, x, y, 0)
                        try {
                            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                            assertTrue("Voice body gesture injection failed", inst.uiAutomation.injectInputEvent(event, true))
                        } finally { event.recycle() }
                    }
                    motion(MotionEvent.ACTION_DOWN, start)
                    for (step in 1..12) {
                        SystemClock.sleep(35)
                        motion(MotionEvent.ACTION_MOVE, start + (end - start) * step / 12f)
                    }
                    motion(MotionEvent.ACTION_UP, end)
                }
                val originalCentral = Rect().also(central::getBoundsInScreen)
                fun movedForward(): Boolean {
                    // Exclude transient off-window or uncomposed accessibility trees.
                    val pinnedClose = findActionNow("إغلاق")?.let { Rect().also(it::getBoundsInScreen) }
                    val pinnedStop = findActionNow("إيقاف")?.let { Rect().also(it::getBoundsInScreen) }
                    if (pinnedClose != closeBounds || pinnedStop != stopBounds) return false
                    val current = findActionNow("أنهِ التسجيل")
                    val bounds = current?.let { Rect().also(it::getBoundsInScreen) }
                    return bounds == null || bounds.top < originalCentral.top - 2
                }
                fun waitForMovement(): Boolean {
                    val deadline = SystemClock.uptimeMillis() + 3_000
                    var consecutive = 0
                    while (SystemClock.uptimeMillis() < deadline) {
                        consecutive = if (movedForward()) consecutive + 1 else 0
                        if (consecutive >= 2) return true
                        SystemClock.sleep(100)
                    }
                    return false
                }
                // The deliberately long transcript in a 400dp fixture must overflow.
                // Prefer Compose's real accessible scroll action; if unavailable or
                // no movement is observed, try one direct touch gesture.
                val (forwardId, forwardNode) = scrollAction(forward = true)
                val semanticAccepted = forwardNode?.performAction(forwardId) == true
                var moved = semanticAccepted && waitForMovement()
                if (!moved) {
                    swipeBody(forward = true)
                    moved = waitForMovement()
                }
                assertTrue("Overflowing voice body did not move after scroll action/gesture (semanticAccepted=$semanticAccepted)",
                    moved)
                assertEquals(closeBounds, Rect().also(action("إغلاق")::getBoundsInScreen))
                assertEquals(stopBounds, Rect().also(action("إيقاف")::getBoundsInScreen))
                inst.runOnMainSync {
                    assertEquals(transcript, checkNotNull(fixtureController).state.liveTranscript)
                    assertEquals(VoicePhase.LISTENING, checkNotNull(fixtureController).state.phase)
                }
                Log.i("VoiceOverlayFixture", "tap Stop")
                tap(inst, action("إيقاف"), sync = false)
                // After stopping, the fixed Speak control must be enabled even
                // if the central Start speaking icon is above the scroll viewport.
                action("تحدث")
                // Return to the beginning and retain the original central icon
                // assertion as well as the always-reachable fixed footer.
                repeat(6) {
                    if (findActionNow("ابدأ التحدث") != null) return@repeat
                    val (backwardId, backwardNode) = scrollAction(forward = false)
                    if (backwardNode?.performAction(backwardId) != true) swipeBody(forward = false)
                    SystemClock.sleep(400)
                }
                action("ابدأ التحدث")
                inst.runOnMainSync {
                    assertEquals("Stop must end the synthetic listening state",
                        VoicePhase.IDLE, checkNotNull(fixtureController).state.phase)
                }
                Log.i("VoiceOverlayFixture", "tap Close")
                tap(inst, action("إغلاق"), sync = false)
                val closeDeadline = SystemClock.uptimeMillis() + 4_000
                while (!closed.value && SystemClock.uptimeMillis() < closeDeadline) {
                    SystemClock.sleep(50)
                }
                assertTrue("Closing the overlay should remain possible", closed.value)
                Log.i("VoiceOverlayFixture", "controls verified")
            } finally {
                inst.runOnMainSync {
                    fixtureController?.destroy()
                    activity.finish()
                }
            }
        }
    }
    @Test
    fun unavailableProviderOffersSetupAndDoesNotExposeRecordingAction() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        var fixtureController: VoiceController? = null
        try {
            inst.runOnMainSync {
                val controller = VoiceController(activity) { error("Unexpected voice transcript") }
                fixtureController = controller
                controller.state.recognitionAvailability = LocalRecognitionAvailability.PROVIDER_UNAVAILABLE
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        Box(Modifier.fillMaxSize()) {
                            VoiceModeOverlay(controller, arabic.value) {}
                        }
                    }
                }
            }
            awaitText(inst, context.packageName, "Offline dictation unavailable", waitForIdle = false)
            awaitText(inst, context.packageName, "Open voice input settings", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "Open voice input settings")
            awaitText(inst, context.packageName, "Recheck offline recognizer", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "Recheck offline recognizer")
            val mic = awaitText(inst, context.packageName, "Speak", waitForIdle = false, exactLabel = true)
            assertTrue("Unavailable provider must not expose an enabled microphone action",
                generateSequence(mic) { it.parent }.none { it.isClickable && it.isEnabled })
            inst.runOnMainSync { arabic.value = true }
            awaitText(inst, context.packageName, "فتح إعدادات الإدخال الصوتي", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "فتح إعدادات الإدخال الصوتي")
            awaitText(inst, context.packageName, "إعادة التحقق", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "إعادة التحقق")
            val micAr = awaitText(inst, context.packageName, "تحدث", waitForIdle = false, exactLabel = true)
            assertTrue(generateSequence(micAr) { it.parent }.none { it.isClickable && it.isEnabled })
            inst.runOnMainSync { assertEquals(VoicePhase.IDLE, checkNotNull(fixtureController).state.phase) }
        } finally {
            inst.runOnMainSync {
                fixtureController?.destroy()
                activity.finish()
            }
        }
    }

}

/**
 * Component-host actual catalog acceptance: no scroll, fake voice metadata,
 * microphone permission, recognizer, playback, network or system setting.
 */
class VoiceCatalogActualUiTest {
    @Test
    fun settingsReadinessAndBilingualOfflineCatalog() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments()
            .getString("voiceCatalogActualFixture") == "true")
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
                data class Screen(
                    val window: Int,
                    val bounds: Rect,
                    val nodes: List<AccessibilityNodeInfo>
                )
                fun screen(expectedWindow: Int? = modalWindowId): Screen? {
                    val root = inst.uiAutomation.rootInActiveWindow ?: return null
                    if (root.packageName?.toString() != packageName ||
                        (expectedWindow != null && root.windowId != expectedWindow)) return null
                    val window = root.windowId
                    val viewport = Rect().also(root::getBoundsInScreen)
                    val metrics = activity.resources.displayMetrics
                    if (!viewport.intersect(0, 0, metrics.widthPixels, metrics.heightPixels)) return null
                    val pending = ArrayDeque<AccessibilityNodeInfo>()
                    val nodes = mutableListOf<AccessibilityNodeInfo>()
                    pending.add(root)
                    var visited = 0
                    while (pending.isNotEmpty() && visited++ < 512) {
                        val node = pending.removeFirst()
                        val bounds = Rect().also(node::getBoundsInScreen)
                        if (node.windowId == window && node.packageName?.toString() == packageName &&
                            node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0 &&
                            viewport.contains(bounds)) nodes += node
                        for (index in 0 until node.childCount) node.getChild(index)?.let(pending::add)
                    }
                    // Reject incomplete scans rather than infer absence from a partial tree.
                    if (pending.isNotEmpty() || nodes.isEmpty()) return null
                    val active = inst.uiAutomation.rootInActiveWindow ?: return null
                    if (active.windowId != window || active.packageName?.toString() != packageName) return null
                    return Screen(window, viewport, nodes)
                }
                fun rect(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
                fun exact(node: AccessibilityNodeInfo, label: String) =
                    node.text?.toString() == label || node.contentDescription?.toString() == label
                fun labelVisible(scan: Screen, label: String, textOnly: Boolean = true): Boolean =
                    scan.nodes.any { node ->
                        (if (textOnly) node.text?.toString() == label else exact(node, label)) &&
                            rect(node).height() >= textMinPx
                    }
                fun isRadio(node: AccessibilityNodeInfo): Boolean =
                    node.className?.toString() == "android.widget.RadioButton" ||
                        (node.isCheckable && node.className?.toString() != "android.widget.Switch" &&
                            node.isClickable)
                fun control(scan: Screen, label: String, radio: Boolean = false): AccessibilityNodeInfo? {
                    val candidates = scan.nodes.filter { exact(it, label) }.mapNotNull { named ->
                        generateSequence(named) { it.parent }.firstOrNull { node ->
                            node.windowId == scan.window && node.packageName?.toString() == packageName &&
                                node.isVisibleToUser && scan.bounds.contains(rect(node)) &&
                                (if (radio) isRadio(node) && node.isClickable
                                else node.className?.toString() == "android.widget.Button" || node.isClickable)
                        }
                    }.distinct()
                    return candidates.singleOrNull()
                }
                fun minimumTarget(node: AccessibilityNodeInfo): Boolean =
                    rect(node).let { it.width() >= minPx && it.height() >= minPx }
                fun chosen(node: AccessibilityNodeInfo) = node.isChecked || node.isSelected
                fun awaitScreen(
                    reason: String,
                    expectedWindow: Int? = modalWindowId,
                    predicate: (Screen) -> Boolean
                ): Screen {
                    val deadline = minOf(fixtureDeadline, SystemClock.uptimeMillis() + 7_000L)
                    var previousWindow: Int? = null
                    while (SystemClock.uptimeMillis() < deadline) {
                        val current = screen(expectedWindow)
                        if (current != null && predicate(current)) {
                            if (previousWindow == current.window) return current
                            previousWindow = current.window
                        } else previousWindow = null
                        SystemClock.sleep(100)
                    }
                    error("Catalog acceptance missing $reason at $traceStage")
                }
                fun tapControl(label: String, radio: Boolean = false, inModal: Boolean = true) {
                    assertIdle()
                    val window = if (inModal) checkNotNull(modalWindowId) else null
                    val scan = awaitScreen("enabled exact action", window) {
                        control(it, label, radio)?.let { node -> node.isEnabled && node.isClickable &&
                            minimumTarget(node) } == true
                    }
                    val target = checkNotNull(control(scan, label, radio))
                    val before = rect(target)
                    val fresh = checkNotNull(screen(scan.window))
                    val current = checkNotNull(control(fresh, label, radio))
                    assertTrue("Stale, clipped or disabled catalog action",
                        current.isEnabled && current.isClickable && minimumTarget(current) &&
                            rect(current) == before)
                    val active = checkNotNull(inst.uiAutomation.rootInActiveWindow)
                    assertTrue("Catalog action must remain on the observed own window",
                        active.windowId == fresh.window && active.packageName?.toString() == packageName)
                    // Existing instrumented touchscreen injection, not semantics dispatch.
                    tap(inst, current)
                    assertIdle()
                }
                fun openSheet(title: String) {
                    assertTrue("Already-open catalog", modalWindowId == null)
                    tapControl(title, inModal = false)
                    val active = awaitScreen("actual own modal title", null) {
                        labelVisible(it, title)
                    }
                    modalWindowId = active.window
                }
                fun dismissSheet(title: String, recheck: String, header: String) {
                    val before = awaitScreen("visible catalog before Back") {
                        labelVisible(it, title) && labelVisible(it, header) &&
                            control(it, recheck)?.let(::minimumTarget) == true
                    }
                    assertEquals(modalWindowId, before.window)
                    assertIdle()
                    inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    awaitScreen("return to overlay icon", null) { scan ->
                        !labelVisible(scan, title) && !labelVisible(scan, header) &&
                            control(scan, recheck) == null &&
                            control(scan, title)?.let { it.isEnabled && it.isClickable } == true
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
                    fun commonSummary(scan: Screen, enabled: Boolean): Boolean =
                        labelVisible(scan, title) && labelVisible(scan, header) &&
                            control(scan, recheck)?.let { minimumTarget(it) && it.isEnabled == enabled } == true
                    fun countsVisibleTogether(scan: Screen, data: Metadata): Boolean =
                        commonSummary(scan, true) && listOf("en", "ar").all {
                            labelVisible(scan, countLabel(data, it))
                        } && labelVisible(scan, zeroNote) == data.names.values.any { it.isEmpty() }
                    fun modalRadioRows(scan: Screen, known: Set<String>): List<Pair<String, AccessibilityNodeInfo>>? {
                        val rows = scan.nodes.filter { isRadio(it) && it.isClickable }.distinct()
                        val named = rows.map { row ->
                            val labels = scan.nodes.filter { named ->
                                generateSequence(named) { it.parent }.any { it == row }
                            }.flatMap { named -> listOfNotNull(named.text?.toString(),
                                named.contentDescription?.toString()) }
                                .filter { it in known }.distinct()
                            val label = labels.singleOrNull() ?: return null
                            label to row
                        }
                        return named.takeIf { it.map { pair -> pair.first }.distinct().size == it.size }
                    }
                    fun verifyPage(data: Metadata, language: String, index: Int) {
                        assertIdle()
                        assertEquals("Navigation changed actual selected name", data.selected, selectedName())
                        val group = data.pages(language)
                        assertTrue("Expected independent page out of range",
                            if (group.isEmpty()) index == 0 else index in group.indices)
                        val expected = group.getOrNull(index).orEmpty()
                        val known = data.names.values.flatten().toSet() + filters.values
                        assertTrue("Voice metadata collides with filter labels",
                            data.names.values.flatten().none { it in filters.values })
                        val scan = awaitScreen("simultaneous summaries and exact page controls") { current ->
                            if (!countsVisibleTogether(current, data) || !labelVisible(current, choose))
                                return@awaitScreen false
                            val rows = modalRadioRows(current, known) ?: return@awaitScreen false
                            val byName = rows.toMap()
                            val names = rows.filter { it.first !in filters.values }
                                .sortedBy { rect(it.second).top }.map { it.first }
                            if (names != expected || rows.size != expected.size + 2 ||
                                rows.any { (_, node) -> !minimumTarget(node) || !node.isEnabled })
                                return@awaitScreen false
                            if (filters.any { (code, name) ->
                                    byName[name]?.let { chosen(it) == (code == language) } != true })
                                return@awaitScreen false
                            if (expected.any { name ->
                                    byName[name]?.let { chosen(it) == (name == data.selected) } != true })
                                return@awaitScreen false
                            if (labelVisible(current, empty) != group.isEmpty()) return@awaitScreen false
                            val cap = data.names.getValue(language).size > data.choices(language).size
                            if (labelVisible(current, capLabel(data, language)) != cap) return@awaitScreen false
                            val previous = control(current, prev)
                            val following = control(current, next)
                            if (group.size > 1) {
                                labelVisible(current, pageLabel(index, group.size)) &&
                                    previous?.let { minimumTarget(it) && it.isEnabled == (index > 0) } == true &&
                                    following?.let { minimumTarget(it) && it.isEnabled == (index < group.lastIndex) } == true
                            } else {
                                previous == null && following == null &&
                                    current.nodes.none { node ->
                                        val text = node.text?.toString().orEmpty()
                                        text.startsWith(if (ar) "الصفحة " else "Page ")
                                    }
                            }
                        }
                        assertTrue("Exact active modal was lost", scan.window == modalWindowId)
                        assertEquals("Navigation changed selected voice", data.selected, selectedName())
                        assertIdle()
                    }
                    fun inspectStage(stage: String, ready: Boolean): Pair<String, Metadata?> {
                        traceStage = "$lang:$stage"
                        assertIdle()
                        if (!ready) {
                            awaitScreen("unavailable engine with disabled Recheck") { scan ->
                                commonSummary(scan, false) && labelVisible(scan, unavailable) &&
                                    !labelVisible(scan, choose) &&
                                    filters.values.none { control(scan, it, radio = true) != null }
                            }
                            return "ENGINE_UNAVAILABLE" to null
                        }
                        val data = metadata()
                        val observed = awaitScreen("both independent totals or explicit query failure") { scan ->
                            commonSummary(scan, true) && (countsVisibleTogether(scan, data) ||
                                labelVisible(scan, queryFailure))
                        }
                        if (labelVisible(observed, queryFailure)) {
                            assertTrue("Query failure conflicts with independently nonempty metadata",
                                data.names.values.all { it.isEmpty() })
                            assertEquals(com.silentexec.android.voice.LocalVoiceCatalog.QueryUnavailable,
                                onMain { controller.queryOfflineVoiceCatalog() })
                            assertTrue("Unknown query must not present choices",
                                !labelVisible(observed, choose) &&
                                    filters.values.none { control(observed, it, radio = true) != null })
                            return "QUERY_UNAVAILABLE" to null
                        }
                        // Expanded layout must display both totals, applicable zero-pack
                        // note and Recheck together in this single unscrolled snapshot.
                        assertTrue(countsVisibleTogether(observed, data))
                        val initial = data.initialLanguage(ar)
                        verifyPage(data, initial, data.selectedPage(initial))
                        return "COUNTS_MATCH" to data
                    }
                    traceStage = "$lang:OPEN"
                    openSheet(title)
                    val initialScan = screen()
                    if (initialScan != null && labelVisible(initialScan, initializing) &&
                        onMain { controller.playbackReadiness } ==
                            com.silentexec.android.voice.LocalPlaybackSession.Readiness.INITIALIZING) {
                        pendingActuallyVisible = true
                    }
                    val ready = waitForReadiness() ==
                        com.silentexec.android.voice.LocalPlaybackSession.Readiness.READY
                    val (opened, firstData) = inspectStage("OPEN", ready)
                    selectedOnce?.let { assertEquals(it, selectedName()) }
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
                            tapControl(filters.getValue(language), radio = true)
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
                            tapControl(filters.getValue(other), radio = true)
                            tapControl(filters.getValue(nonempty), radio = true)
                            var page = firstData.selectedPage(nonempty)
                            verifyPage(firstData, nonempty, page)
                            val choices = firstData.choices(nonempty)
                            val name = choices.lastOrNull { it != firstData.selected } ?: choices.last()
                            val wanted = choices.indexOf(name) / 2
                            while (page < wanted) { tapControl(next); page++; verifyPage(firstData, nonempty, page) }
                            while (page > wanted) { tapControl(prev); page--; verifyPage(firstData, nonempty, page) }
                            tapControl(name, radio = true)
                            assertEquals("Actual selected metadata name did not update", name, selectedName())
                            selectedOnce = name
                            retained = name
                            val after = metadata()
                            assertEquals(firstData.names, after.names)
                            assertEquals(name, after.selected)
                            // Selection updates the metadata choice, not the catalog\u0027s frozen
                            // option list. Only Recheck/reopen may rebuild the capped tail.
                            val displayed = firstData.copy(selected = name)
                            verifyPage(displayed, nonempty, page)
                            tapControl(filters.getValue(other), radio = true)
                            verifyPage(displayed, other, displayed.selectedPage(other))
                            tapControl(filters.getValue(nonempty), radio = true)
                            verifyPage(displayed, nonempty, displayed.selectedPage(nonempty))
                            displayedData = displayed
                            expectedData = after
                            mark("$lang:SELECTION:CLICKED_METADATA_ONLY")
                        } else {
                            if (selectedOnce != null) assertEquals(selectedOnce, selectedName())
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
                        tapControl(filters.getValue(chosenLanguage), radio = true)
                        tapControl(filters.getValue(opposite), radio = true)
                        verifyPage(expected, opposite, expected.selectedPage(opposite))
                    }
                    if (ready) {
                        traceStage = "$lang:RECHECK"
                        tapControl(recheck)
                        val (checked, after) = inspectStage("RECHECK", true)
                        assertEquals("Catalog outcome changed in locked offline fixture", opened, checked)
                        assertEquals(expectedData, after)
                        assertEquals(retained, selectedName())
                        mark("$lang:RECHECK:$checked")
                    }
                    traceStage = "$lang:DISMISS"
                    dismissSheet(title, recheck, header)
                    traceStage = "$lang:REOPEN"
                    openSheet(title)
                    val (reopened, afterReopen) = inspectStage("REOPEN", ready)
                    assertEquals("Catalog outcome changed in locked offline fixture", opened, reopened)
                    assertEquals(expectedData, afterReopen)
                    assertEquals(retained, selectedName())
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

class ChatMarkdownUiTest {
    @Test
    fun missingLocalChatModelShowsErrorAndKeepsUserTurn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val previousSource = settings.inferenceSource
        val previousModel = settings.activeModelFile
        val prompt = "Synthetic local readiness fixture"
        val missingModel = "test-missing-" + java.util.UUID.randomUUID() + ".litertlm"
        var activity: MainActivity? = null
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = missingModel
            val started = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = started
            lateinit var vm: SilentExecSessionViewModel
            var originalCount = 0
            inst.runOnMainSync {
                vm = ViewModelProvider(started)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                originalCount = vm.chatState.messages.size
                vm.chatState.composerText = prompt
            }
            // Poll the exact, enabled action rather than the first label snapshot.
            val send = awaitAction(inst, context.packageName, "Send")
            inst.runOnMainSync { assertEquals(prompt, vm.chatState.composerText) }
            tap(inst, send, sync = false)
            val errorPrefix = "The local model could not be prepared."
            awaitText(inst, context.packageName, errorPrefix, waitForIdle = false)
            inst.runOnMainSync {
                val turns = vm.chatState.messages.drop(originalCount)
                assertEquals(listOf(ChatRole.USER, ChatRole.SYSTEM_ERROR), turns.map { it.role })
                assertEquals(prompt, turns.first().content)
                assertTrue(turns.last().content.startsWith(errorPrefix))
                assertTrue("Failed load must not leave a streaming placeholder", turns.none { it.isStreaming })
                assertTrue("Chat must leave its busy state", !vm.chatState.isStreaming && !vm.chatState.isModelLoading)
            }
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = previousSource
            settings.activeModelFile = previousModel
        }
    }

    @Test
    fun remoteAttachmentApprovalGatesDocumentAndImageInLoopback() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldBase = settings.openAiApiBase
        val oldModel = settings.openAiApiModel
        val oldKey = settings.openAiApiKey
        val listener = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.atomic.AtomicBoolean(false)
        val replyMarker = "Synthetic approval received"
        val exchange = java.util.concurrent.FutureTask(java.util.concurrent.Callable {
            listener.soTimeout = 20_000
            listener.accept().use { socket ->
                accepted.set(true)
                socket.soTimeout = 5_000
                val input = java.io.DataInputStream(socket.getInputStream().buffered())
                @Suppress("DEPRECATION")
                fun headerLine() = input.readLine() ?: error("Unexpected end of request")
                check(headerLine().startsWith("POST /v1/chat/completions "))
                var length = -1
                while (true) {
                    val line = headerLine()
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        length = line.substringAfter(':').trim().toInt()
                    }
                    check(!line.startsWith("Authorization:", ignoreCase = true))
                }
                check(length in 1..65_536)
                val body = ByteArray(length)
                input.readFully(body)
                val response = "data: {\"choices\":[{\"delta\":{\"content\":\"$replyMarker\"}}]}\n\ndata: [DONE]\n\n"
                val bytes = response.toByteArray(Charsets.UTF_8)
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    write(bytes)
                    flush()
                }
                body.toString(Charsets.UTF_8)
            }
        })
        Thread(exchange, "synthetic-chat-loopback").apply { isDaemon = true; start() }
        var activity: MainActivity? = null
        try {
            // No real provider or credentials are used by the fixture.
            settings.openAiApiBase = "http://127.0.0.1:${listener.localPort}/v1"
            settings.openAiApiKey = ""
            settings.openAiApiModel = "synthetic-privacy-fixture"
            settings.inferenceSource = InferenceSource.OPENAI_COMPAT
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = launched
            val draft = "Review fixture note"
            val fixture = ChatAttachment(
                kind = AttachmentKind.DOCUMENT,
                displayName = "synthetic-note.txt",
                mimeType = "text/plain",
                sizeBytes = 9,
                extractedText = "test only"
            )
            lateinit var vm: SilentExecSessionViewModel
            val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888)
            val png = try {
                bitmap.eraseColor(Color.BLUE)
                ByteArrayOutputStream().use { output ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            val imageData = "data:image/png;base64," + android.util.Base64.encodeToString(
                png, android.util.Base64.NO_WRAP
            )
            val image = ChatAttachment(
                kind = AttachmentKind.IMAGE,
                displayName = "synthetic-patch.png",
                mimeType = "image/png",
                sizeBytes = png.size.toLong(),
                imageBytes = png,
                base64DataUrl = imageData
            )
            var messageCount = 0
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.showPermissionsHub = false
                vm.uiState.isArabic = false
                vm.chatState.isAgentMode = false
                vm.chatState.composerText = draft
                vm.chatState.pendingAttachments.clear()
                vm.chatState.pendingAttachments.addAll(listOf(fixture, image))
                messageCount = vm.chatState.messages.size
            }
            tap(inst, awaitAction(inst, context.packageName, "Send"), sync = false)
            awaitText(inst, context.packageName, "Send attachments to an external provider?")
            inst.runOnMainSync {
                assertEquals(messageCount, vm.chatState.messages.size)
                assertTrue(!vm.chatState.isStreaming)
            }
            tap(inst, awaitText(inst, context.packageName, "Cancel"), sync = false)
            awaitText(inst, context.packageName, draft)
            inst.runOnMainSync {
                assertEquals(draft, vm.chatState.composerText)
                assertEquals(listOf(fixture, image), vm.chatState.pendingAttachments.toList())
                assertEquals(messageCount, vm.chatState.messages.size)
                assertTrue(!vm.chatState.isStreaming)
            }
            assertTrue("Cancel must not reach the mock provider", !accepted.get())
            tap(inst, awaitAction(inst, context.packageName, "Send"), sync = false)
            awaitText(inst, context.packageName, "Send attachments to an external provider?")
            awaitText(inst, context.packageName, "127.0.0.1")
            assertTrue("Preview must not reach the mock provider", !accepted.get())
            tap(inst, awaitText(inst, context.packageName, "Send to provider"), sync = false)
            val body = exchange.get(8, java.util.concurrent.TimeUnit.SECONDS)
            val request = org.json.JSONObject(body)
            assertEquals("synthetic-privacy-fixture", request.getString("model"))
            val messages = request.getJSONArray("messages")
            val user = messages.getJSONObject(messages.length() - 1)
            assertEquals("user", user.getString("role"))
            val parts = user.getJSONArray("content")
            assertEquals(2, parts.length())
            val textPart = parts.getJSONObject(0)
            assertEquals("text", textPart.getString("type"))
            assertTrue(textPart.getString("text").contains(draft))
            assertTrue(textPart.getString("text").contains("test only"))
            val imagePart = parts.getJSONObject(1)
            assertEquals("image_url", imagePart.getString("type"))
            assertEquals(imageData, imagePart.getJSONObject("image_url").getString("url"))
            awaitText(inst, context.packageName, replyMarker)
        } finally {
            listener.close()
            exchange.cancel(true)
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.openAiApiBase = oldBase
            settings.openAiApiModel = oldModel
            settings.openAiApiKey = oldKey
        }
    }


    @Test
    fun permissionSettingsExplainsScreenControlWithoutImplyingChatRequiresIt() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val openings = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        com.silentexec.android.ui.screens.SettingsPermissionsCard(arabic.value) { openings.incrementAndGet() }
                    }
                }
            }
            val cases = listOf(
                "Regular chat does not require it." to "Manage permissions",
                "الدردشة العادية لا تحتاج إليه." to "إدارة الأذونات"
            )
            val minPixels = (48 * activity.resources.displayMetrics.density).toInt()
            cases.forEachIndexed { index, (explanation, label) ->
                inst.runOnMainSync { arabic.value = index == 1 }
                awaitText(inst, context.packageName, explanation)
                val named = awaitText(inst, context.packageName, label)
                val action = generateSequence(named) { it.parent }.firstOrNull {
                    it.isClickable && it.isEnabled && it.isVisibleToUser
                } ?: throw AssertionError("No enabled, visible permissions action for $label")
                val bounds = Rect().also { action.getBoundsInScreen(it) }
                assertTrue("Permission hub control must be at least 48dp", bounds.width() >= minPixels && bounds.height() >= minPixels)
                tap(inst, action)
                assertEquals(index + 1, openings.get())
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun coldFloatingCommandOpensEditableDraftWithoutStartingAgent() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldTask = TaskStateStore.load(context)
        val draft = "Synthetic floating draft 814"
        var activity: MainActivity? = null
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = "test-missing-" + java.util.UUID.randomUUID() + ".litertlm"
            val started = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_EXECUTE_COMMAND)
                .putExtra(MainActivity.EXTRA_COMMAND, draft)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = started
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(started)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                assertEquals(draft, vm.chatState.composerText)
                assertEquals(AgentTab.AGENT, vm.uiState.activeTab)
                assertTrue("The intent extra must be consumed", !started.intent.hasExtra(MainActivity.EXTRA_COMMAND))
            }
            assertTrue("Draft must be editable in the visible composer",
                awaitText(inst, context.packageName, draft, waitForIdle = false, exactLabel = true).isEditable)
            inst.runOnMainSync {
                assertTrue("Opening a draft must not start Agent execution", !vm.uiState.isRunning)
                assertTrue("Opening a draft must not attempt model load", !vm.chatState.isModelLoading)
                assertTrue("Opening a draft must not create an Agent trace", vm.uiState.traceItems.isEmpty())
                assertEquals(oldTask, TaskStateStore.load(context))
            }
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
        }
    }

    @Test
    fun interruptedTaskSurvivesMissingLocalModelOnResume() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldExecutionMode = settings.executionMode
        val oldTask = TaskStateStore.load(context)
        val goal = "Synthetic interrupted task"
        val saved = PersistedTaskState(goal, AgentWorkingMemory(goal), stepHistory = listOf("synthetic step"))
        val missingModel = "test-missing-" + java.util.UUID.randomUUID() + ".litertlm"
        var activity: MainActivity? = null
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE
            settings.activeModelFile = missingModel
            TaskStateStore.save(context, saved)
            assertEquals("Fixture must be saved before launching", saved, TaskStateStore.load(context))
            // Start a fresh activity, not the emulator smoke activity or a prior test's task.
            val started = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = started
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(started)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.isArabic = false
                vm.chatState.isAgentMode = false
                vm.uiState.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE
                assertEquals("MainActivity must load the saved checkpoint", saved, vm.uiState.resumableTask)
                assertTrue("The agent must be idle before Resume", !vm.uiState.isRunning)
            }
            awaitText(inst, context.packageName, goal, waitForIdle = false)
            val draft = "Synthetic editable draft"
            lateinit var originalTrace: List<com.silentexec.android.ui.TraceItem>
            var originalPhase: com.silentexec.android.core.AgentPhase? = null
            inst.runOnMainSync {
                originalTrace = vm.uiState.traceItems.toList()
                originalPhase = vm.uiState.currentPhase
                assertTrue("Fixture must not enable real screen control",
                    com.silentexec.android.exec.SilentExecAccessibilityService.get() == null)
                assertEquals(com.silentexec.android.core.ExecutionMode.INTERACTIVE, settings.executionMode)
                assertTrue(!vm.agentModelWork.hasOutstandingWork())
                vm.chatState.composerText = draft
                // A stale UI capability cache must not bypass the live service check.
                // No accessibility service is enabled or replaced by this fixture.
                vm.uiState.accessibilityEnabled = true
            }
            assertTrue("Draft must be editable in the visible Chat composer before Resume",
                awaitText(inst, context.packageName, draft, waitForIdle = false, exactLabel = true).isEditable)
            val permissionNotice = "Screen control is not connected. Enable SilentExec in Manage permissions, then retry manually. Chat and simulation do not need this permission."
            val interactiveResume = awaitTextButton(inst, context.packageName, "Resume")
            val toast = inst.uiAutomation.executeAndWaitForEvent(
                { tap(inst, interactiveResume, sync = false) },
                { event ->
                    event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.text.any { it.toString() == permissionNotice }
                },
                5_000
            )
            toast.recycle()
            val permissionDeadline = SystemClock.uptimeMillis() + 5_000
            var livePermissionRechecked = false
            while (!livePermissionRechecked && SystemClock.uptimeMillis() < permissionDeadline) {
                inst.runOnMainSync {
                    livePermissionRechecked = !vm.uiState.accessibilityEnabled
                }
                if (!livePermissionRechecked) SystemClock.sleep(100)
            }
            assertTrue("Resume must refresh stale screen-control capability", livePermissionRechecked)
            inst.runOnMainSync {
                assertTrue("Permission rejection must not start an Agent run", !vm.uiState.isRunning)
                assertTrue("Permission rejection must not begin model preparation", !vm.agentModelWork.hasOutstandingWork())
                assertEquals(originalTrace, vm.uiState.traceItems.toList())
                assertEquals(originalPhase, vm.uiState.currentPhase)
                assertEquals(draft, vm.chatState.composerText)
                assertEquals(saved, vm.uiState.resumableTask)
                assertEquals(saved, TaskStateStore.load(context))
                assertTrue(com.silentexec.android.exec.SilentExecAccessibilityService.get() == null)
                // Simulation does not require screen control. Explicitly select it
                // before a second user Resume, exercising real missing-model handling.
                settings.executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN
                vm.uiState.executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN
                assertEquals(com.silentexec.android.core.ExecutionMode.DRY_RUN, settings.executionMode)
                assertEquals(com.silentexec.android.core.ExecutionMode.DRY_RUN, vm.uiState.executionMode)
            }
            assertTrue("Permission rejection must retain the visible editable Chat draft",
                awaitText(inst, context.packageName, draft, waitForIdle = false, exactLabel = true).isEditable)
            inst.waitForIdleSync()
            tap(inst, awaitTextButton(inst, context.packageName, "Resume"), sync = true)
            val deadline = SystemClock.uptimeMillis() + 10_000
            var sawMissingModel = false
            while (!sawMissingModel && SystemClock.uptimeMillis() < deadline) {
                inst.runOnMainSync {
                    sawMissingModel = !vm.uiState.isRunning && vm.uiState.traceItems.any {
                        it is com.silentexec.android.ui.TraceItem.Error &&
                            it.message == "The local model could not be loaded. Choose a compatible model in Models."
                    }
                }
                if (!sawMissingModel) SystemClock.sleep(100)
            }
            assertTrue("Resume must reach the missing model failure", sawMissingModel)
            assertEquals("A failed model preparation must retain the saved checkpoint",
                saved, TaskStateStore.load(context))
            awaitTextButton(inst, context.packageName, "Resume")

            // An intervening save must not turn a tap on the old banner into a
            // dismissal of the new task. Refresh the banner, then dismiss it explicitly.
            val replacementGoal = "Newer synthetic checkpoint"
            val replacement = PersistedTaskState(
                replacementGoal, AgentWorkingMemory(replacementGoal), checkpointId = "replacement"
            )
            TaskStateStore.save(context, replacement)
            tap(inst, awaitAction(inst, context.packageName, "Dismiss interrupted task"), sync = false)
            awaitText(inst, context.packageName, replacementGoal, waitForIdle = false)
            assertEquals("Stale Dismiss must not erase the replacement", replacement, TaskStateStore.load(context))
            tap(inst, awaitAction(inst, context.packageName, "Dismiss interrupted task"))
            inst.runOnMainSync {
                assertEquals(null, vm.uiState.resumableTask)
                assertEquals(null, TaskStateStore.load(context))
            }
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.executionMode = oldExecutionMode
            if (oldTask == null) TaskStateStore.clear(context) else TaskStateStore.save(context, oldTask)
        }
    }

    @Test
    fun interruptedTaskDismissHasAccessibleTouchTargetInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val dismissals = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        androidx.compose.foundation.layout.Row {
                            com.silentexec.android.ui.screens.InterruptedTaskControls(
                                arabic.value, { error("Unexpected task resume") }, { dismissals.incrementAndGet() }
                            )
                        }
                    }
                }
            }
            val minPixels = (48 * activity.resources.displayMetrics.density).toInt()
            listOf("Dismiss interrupted task", "تجاهل المهمة المتوقفة").forEachIndexed { index, label ->
                inst.runOnMainSync { arabic.value = index == 1 }
                val action = awaitAction(inst, context.packageName, label)
                val bounds = Rect().also { action.getBoundsInScreen(it) }
                assertTrue("Dismiss action must be at least 48dp", bounds.width() >= minPixels && bounds.height() >= minPixels)
                tap(inst, action)
                assertEquals(index + 1, dismissals.get())
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun oneShotRecoveryOnlyOffersDismissInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val dismissals = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        androidx.compose.foundation.layout.Row {
                            com.silentexec.android.ui.screens.InterruptedTaskControls(
                                arabic.value, { error("One-shot task must never resume") },
                                { dismissals.incrementAndGet() }, reviewOnly = true
                            )
                        }
                    }
                }
            }
            listOf("Dismiss checkpoint", "حذف النقطة").forEachIndexed { index, label ->
                inst.runOnMainSync { arabic.value = index == 1 }
                val action = awaitTextButton(inst, context.packageName, label)
                val root = inst.uiAutomation.rootInActiveWindow
                    ?: throw AssertionError("No active recovery controls")
                assertEquals(context.packageName, root.packageName?.toString())
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.isVisibleToUser && node.packageName?.toString() == context.packageName) {
                        val forbidden = setOf("Resume", "استئناف")
                        assertTrue("Unexpected Resume semantics", node.text?.toString() !in forbidden &&
                            node.contentDescription?.toString() !in forbidden)
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
                }
                tap(inst, action)
                assertEquals(index + 1, dismissals.get())
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun unreadableCheckpointRequiresExplicitBilingualIsolationConfirmation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val recovery = mutableStateOf(com.silentexec.android.core.UnreadableTaskRecovery(
            com.silentexec.android.core.UnreadableTaskKind.ISOLATABLE, "fixture-version"))
        val confirmations = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        com.silentexec.android.ui.screens.UnreadableCheckpointControls(
                            recovery.value, arabic.value
                        ) { shown ->
                            assertEquals("fixture-version", shown)
                            confirmations.incrementAndGet()
                        }
                    }
                }
            }
            for (ar in listOf(false, true)) {
                inst.runOnMainSync { arabic.value = ar }
                val review = if (ar) "مراجعة الاسترداد" else "Review recovery"
                val keep = if (ar) "إبقاء البيانات" else "Keep data"
                val isolate = if (ar) "عزل النقطة" else "Isolate checkpoint"
                val before = confirmations.get()
                tap(inst, awaitTextButton(inst, context.packageName, review))
                awaitText(inst, context.packageName, if (ar) "عزل نقطة المهمة المحفوظة؟" else "Isolate the saved checkpoint?")
                assertEquals(before, confirmations.get())
                tap(inst, awaitTextButton(inst, context.packageName, keep))
                tap(inst, awaitTextButton(inst, context.packageName, review))
                assertEquals(before, confirmations.get())
                tap(inst, awaitTextButton(inst, context.packageName, isolate))
                assertEquals(before + 1, confirmations.get())
            }
            inst.runOnMainSync {
                arabic.value = false
                recovery.value = com.silentexec.android.core.UnreadableTaskRecovery(
                    com.silentexec.android.core.UnreadableTaskKind.PRESERVE_ONLY)
            }
            awaitText(inst, context.packageName, "Search manually in YouTube")
            val root = inst.uiAutomation.rootInActiveWindow ?: error("No recovery control window")
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            nodes.add(root)
            while (nodes.isNotEmpty()) {
                val n = nodes.removeFirst()
                if (n.isVisibleToUser && n.packageName?.toString() == context.packageName) {
                    val forbidden = setOf("Review recovery", "Isolate checkpoint", "Resume")
                    assertTrue(n.text?.toString() !in forbidden && n.contentDescription?.toString() !in forbidden)
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let(nodes::add)
            }
            assertEquals(2, confirmations.get())
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun imageStarterOffersTextExtractionInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val draft = java.util.concurrent.atomic.AtomicReference("")
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        com.silentexec.android.ui.screens.EmptyChatStarterGrid(arabic.value) { draft.set(it) }
                    }
                }
            }
            tap(inst, awaitText(inst, context.packageName, "Read image text"))
            assertTrue(draft.get().contains("If no text was extracted"))
            inst.runOnMainSync { arabic.value = true }
            tap(inst, awaitText(inst, context.packageName, "قراءة نص صورة"))
            assertTrue(draft.get().contains("إذا لم يُستخرج نص"))
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun runningAgentMissionLabelsPreviewSeparatelyFromExecution() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val fixture = com.silentexec.android.ui.AgentUiState().apply {
            isArabic = false
            isRunning = true
            executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN
            traceItems.add(com.silentexec.android.ui.TraceItem.UserGoal(text = "Open the sample and read its displayed value"))
        }
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(if (fixture.isArabic) ThemeMode.DARK else ThemeMode.LIGHT, fixture.isArabic) {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background
                        ) {
                            Box(Modifier.statusBarsPadding().padding(16.dp)) {
                                com.silentexec.android.ui.components.LiveAgentMissionCard(fixture)
                            }
                        }
                    }
                }
            }
            awaitText(inst, context.packageName, "Preview only", waitForIdle = false)
            capturePermissionEvidence(inst, "agent-preview-en.png")
            inst.runOnMainSync {
                fixture.isArabic = true
                fixture.traceItems.clear()
                fixture.traceItems.add(com.silentexec.android.ui.TraceItem.UserGoal(text = "افتح التطبيق التجريبي واقرأ القيمة المعروضة"))
            }
            awaitText(inst, context.packageName, "معاينة فقط", waitForIdle = false)
            inst.runOnMainSync { fixture.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE }
            awaitText(inst, context.packageName, "قيد التنفيذ", waitForIdle = false)
            capturePermissionEvidence(inst, "agent-running-ar-dark.png")
            inst.runOnMainSync { fixture.isArabic = false }
            awaitText(inst, context.packageName, "Running", waitForIdle = false)
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun settingsDistinguishesRequestedAndObservedLocalContext() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        withFixtureLocale(inst, "en") {
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            try {
                inst.runOnMainSync {
                    assertEquals("en", activity.resources.configuration.locales[0].language)
                    val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                    vm.uiState.showPermissionsHub = false
                    vm.uiState.activeTab = AgentTab.SETTINGS
                    vm.uiState.isArabic = false
                    vm.uiState.inferenceSource = InferenceSource.OFFLINE
                    vm.chatState.contextWindowSize = 32768
                    vm.chatState.activeEngineContextLimit = 4096
                }
                // Mode selection sits above model settings. Verify it is immediately discoverable,
                // then reach the runtime readouts with the same scrolling action as a user.
                awaitText(inst, context.packageName, "Agent mode")
                awaitText(inst, context.packageName, "Requested context: 32768 tokens", scrollForward = true)
                awaitText(inst, context.packageName, "Last observed local context: 4096 tokens", scrollForward = true)
            } finally {
                inst.runOnMainSync { activity.finish() }
            }
        }
    }

    @Test
    fun historyDeleteControlsIdentifyEachConversationInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var vm: SilentExecSessionViewModel
        var original = emptyList<ChatSession>()
        try {
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                original = vm.chatState.sessions.toList()
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.isArabic = false
                vm.chatState.isAgentMode = false
                vm.chatState.sessions.clear()
                vm.chatState.sessions.addAll(listOf(ChatSession(title = "Fixture Alpha"), ChatSession(title = "Fixture Beta")))
            }
            tap(inst, awaitText(inst, context.packageName, "Chat History"))
            fun assertDescription(expected: String) {
                val node = awaitText(inst, context.packageName, expected)
                assertEquals(expected, node.contentDescription?.toString())
            }
            assertDescription("Delete conversation: Fixture Alpha")
            assertDescription("Delete conversation: Fixture Beta")
            inst.runOnMainSync { vm.uiState.isArabic = true }
            assertDescription("حذف المحادثة: Fixture Alpha")
            assertDescription("حذف المحادثة: Fixture Beta")
        } finally {
            inst.runOnMainSync {
                vm.chatState.sessions.clear()
                vm.chatState.sessions.addAll(original)
                activity.finish()
            }
        }
    }

    @Test
    fun rendersFixtureTableAndBilingualCodeCopyControl() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
            fun show(markdown: String, arabic: Boolean) {
                inst.runOnMainSync {
                    vm.uiState.showPermissionsHub = false
                    vm.uiState.activeTab = AgentTab.CHAT
                    vm.uiState.isArabic = arabic
                    vm.uiState.traceItems.clear()
                    vm.chatState.isAgentMode = false
                    vm.chatState.messages.clear()
                    vm.chatState.messages.add(ChatMessage(role = ChatRole.ASSISTANT, content = markdown))
                }
            }
            show("| State | Item |\n| --- | --- |\n| READY-37 | Sample |", arabic = false)
            awaitText(inst, context.packageName, "READY-37")
            val fence = "~~~".replace('~', 96.toChar())
            val code = fence + "kotlin\nval marker = 742\n" + fence
            show(code, arabic = false)
            awaitText(inst, context.packageName, "val marker = 742")
            val copy = awaitText(inst, context.packageName, "Copy code")
            tap(inst, copy)
            awaitText(inst, context.packageName, "Copied")
            var clipped: String? = null
            inst.runOnMainSync {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipped = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
            }
            assertEquals("Only the synthetic code body should be copied", "val marker = 742", clipped)
            show(code, arabic = true)
            awaitText(inst, context.packageName, "نسخ الكود")
            show("![Map preview](https://example.invalid/map.png)", arabic = false)
            awaitText(inst, context.packageName, "Image not loaded: Map preview")
            show("![خريطة](https://example.invalid/map.png)", arabic = true)
            awaitText(inst, context.packageName, "لم تُحمّل الصورة: خريطة")
            show("Local image fixture", arabic = true)
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            val bytes = try {
                bitmap.eraseColor(Color.BLUE)
                ByteArrayOutputStream().use { out ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            inst.runOnMainSync {
                vm.chatState.pendingAttachments.add(ChatAttachment(
                    kind = AttachmentKind.IMAGE,
                    displayName = "fixture.png",
                    mimeType = "image/png",
                    sizeBytes = bytes.size.toLong(),
                    imageBytes = bytes
                ))
            }
            try {
                awaitText(inst, context.packageName, "معاينة fixture.png")
                tap(inst, awaitText(inst, context.packageName, "إزالة fixture.png"))
                inst.waitForIdleSync()
                inst.runOnMainSync {
                    assertTrue("The remove control did not remove the local attachment", vm.chatState.pendingAttachments.isEmpty())
                }
            } finally {
                inst.runOnMainSync { vm.chatState.pendingAttachments.clear() }
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun offlineImageNoticeDistinguishesMissingAndExtractedText() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.activeModelFile = "fixture.gguf"
                vm.uiState.inferenceSource = InferenceSource.OFFLINE
                vm.chatState.isAgentMode = false
                vm.chatState.pendingAttachments.clear()
                vm.chatState.pendingAttachments.add(ChatAttachment(
                    kind = AttachmentKind.IMAGE, displayName = "blank-fixture.png",
                    mimeType = "image/png", sizeBytes = 0L
                ))
            }
            awaitText(inst, context.packageName, "No text was extracted from the images.")
            awaitText(inst, context.packageName, "On-device OCR reads Latin script, not Arabic script.")
            inst.runOnMainSync {
                val image = vm.chatState.pendingAttachments.single()
                vm.chatState.pendingAttachments[0] = image.copy(extractedText = "Synthetic OCR")
            }
            awaitText(inst, context.packageName, "The current model can read extracted text only.")
            inst.runOnMainSync {
                vm.uiState.isArabic = true
                val image = vm.chatState.pendingAttachments.single()
                vm.chatState.pendingAttachments[0] = image.copy(extractedText = null)
            }
            awaitText(inst, context.packageName, "لم يُستخرج نص من الصور.")
            awaitText(inst, context.packageName, "التعرّف على النصوص على الجهاز يدعم الحروف اللاتينية، لا العربية.")
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun retryOfAttachmentTurnKeepsOriginalResponseAndDoesNotSend() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            lateinit var originalIds: List<String>
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                vm.chatState.messages.clear()
                vm.chatState.messages.add(ChatMessage(role = ChatRole.USER, content = "Read the fixture",
                    attachmentNames = listOf("fixture.txt")))
                vm.chatState.messages.add(ChatMessage(role = ChatRole.ASSISTANT, content = "Original fixture response"))
                originalIds = vm.chatState.messages.map { it.id }
            }
            val regenerate = awaitText(inst, context.packageName, "Regenerate")
            tap(inst, regenerate)
            inst.waitForIdleSync()
            awaitText(inst, context.packageName, "Original fixture response")
            inst.runOnMainSync {
                assertEquals(originalIds, vm.chatState.messages.map { it.id })
                assertTrue("Retry without attachments must not start generation", !vm.chatState.isStreaming)
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun voiceTranscriptJoinsAnEditableDraftWithoutSending() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            var messageCount = -1
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.MODELS
                vm.chatState.isAgentMode = false
                vm.chatState.composerText = "Existing draft:"
                messageCount = vm.chatState.messages.size
                activity.acceptVoiceTranscript("VOICE-FIXTURE-72")
            }
            val node = awaitText(inst, context.packageName, "Existing draft: VOICE-FIXTURE-72")
            val field = generateSequence(node) { it.parent }.firstOrNull { it.isEditable }
                ?: error("Transcript is not in an editable UI field")
            val revised = "Edited fixture text"
            val edit = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, revised)
            }
            assertTrue("Could not edit the transcript in the composer",
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, edit))
            awaitText(inst, context.packageName, revised)
            inst.runOnMainSync {
                assertEquals(revised, vm.chatState.composerText)
                assertEquals(messageCount, vm.chatState.messages.size)
                assertTrue("Voice draft started an Agent task", !vm.uiState.isRunning && vm.activeEngine == null)
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun engineSetupShowsMissingModelsWithoutSelectingAProvider() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.activeModelFile = ""
                vm.uiState.apiModel = ""
                vm.uiState.apiBaseUrl = ""
                vm.uiState.showEngineSwitcherSheet = true
            }
            awaitText(inst, context.packageName, "Cloud setup incomplete")
            awaitText(inst, context.packageName, "No local model selected")
            val label = awaitText(inst, context.packageName, "Manage Models & API Keys")
            val button = generateSequence(label) { it.parent }.firstOrNull { it.isClickable && it.isVisibleToUser }
                ?: error("Model management has no accessible click target")
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertEquals(AgentTab.MODELS, vm.uiState.activeTab)
                assertTrue(!vm.uiState.showEngineSwitcherSheet && !vm.uiState.isRunning && vm.activeEngine == null)
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun permissionsExplainScreenControlAndCanBeSkipped() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        withFixtureLocale(inst, "en") {
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            try {
                lateinit var vm: SilentExecSessionViewModel
                inst.runOnMainSync {
                    assertEquals("en", activity.resources.configuration.locales[0].language)
                    vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                    vm.uiState.isArabic = false
                    vm.uiState.showPermissionsHub = true
                }
                awaitText(inst, context.packageName, "Chat does not require screen controls.")
                awaitText(inst, context.packageName, "For screen control")
                awaitText(inst, context.packageName, "Not now")
                capturePermissionEvidence(inst, "permissions-english.png")
                tapPermissionSkip(inst, context.packageName, "Not now", vm)
                assertEquals(null, com.silentexec.android.exec.SilentExecAccessibilityService.get())
            } finally {
                inst.runOnMainSync { activity.finish() }
            }
        }
    }

}

class ChatComposerImeUiTest {
    @Test
    fun composerControlsStayAboveVisibleKeyboardAndDraftSurvivesDismissal() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val savedLanguage = prefs.getString(AppSettings.KEY_LANGUAGE, null)
        val savedLocales = AppCompatDelegate.getApplicationLocales()
        val dark = InstrumentationRegistry.getArguments().getString("composerTheme") == "dark"
        try {
            for (arabic in listOf(false, true)) {
                val language = if (arabic) "ar" else "en"
                assertTrue(prefs.edit().putString(AppSettings.KEY_LANGUAGE, language).commit())
                inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }
                if (InstrumentationRegistry.getArguments().getString("exerciseImeSend") == "true") {
                    check(context.packageName == "com.silentexec.android.debug") { "Debug fixture only" }
                    withComposerLoopback(context) { marker, verifyPost ->
                        verifyLocale(inst, arabic, dark, marker, verifyPost)
                    }
                } else {
                    verifyLocale(inst, arabic, dark)
                }
            }
        } finally {
            val restore = prefs.edit()
            if (savedLanguage == null) restore.remove(AppSettings.KEY_LANGUAGE)
            else restore.putString(AppSettings.KEY_LANGUAGE, savedLanguage)
            assertTrue(restore.commit())
            inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(savedLocales) }
        }
    }

    private fun verifyLocale(
        inst: Instrumentation,
        arabic: Boolean,
        dark: Boolean,
        replyMarker: String? = null,
        verifyPost: ((String) -> Unit)? = null,
    ) {
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val draft = if (verifyPost != null && arabic) "رسالة اختبار لوحة المفاتيح" else "IME fixture 68"
        val vm = arrayOfNulls<SilentExecSessionViewModel>(1)
        fun keyboardTop(): Int? {
            var top: Int? = null
            inst.runOnMainSync {
                val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
                val bottom = insets?.getInsets(ime)?.bottom ?: 0
                if (insets?.isVisible(ime) == true && bottom > 0) {
                    top = activity.windowManager.currentWindowMetrics.bounds.bottom - bottom
                }
            }
            return top
        }
        fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            inst.uiAutomation.rootInActiveWindow?.let(queue::add)
            inst.uiAutomation.windows.mapNotNull { it.root }.forEach(queue::add)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node.packageName?.toString() == context.packageName &&
                    node.isVisibleToUser && predicate(node)) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return null
        }
        try {
            awaitUiFixtureOwner(inst, activity)
            inst.runOnMainSync {
                val state = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm[0] = state
                state.uiState.showPermissionsHub = false
                state.uiState.activeTab = AgentTab.CHAT
                state.uiState.themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT
                assertEquals("Persisted fixture locale must drive UI state", arabic, state.uiState.isArabic)
                state.chatState.isAgentMode = false
                if (verifyPost != null) {
                    state.chatState.messages.clear()
                    state.chatState.pendingAttachments.clear()
                }
                state.chatState.composerText = draft
            }
            val models = if (arabic) "النماذج" else "Models"
            val modelTabVisible = {
                find { it.text?.toString() == models || it.contentDescription?.toString() == models } != null
            }
            // Start each language with a closed keyboard. Let the localized navigation
            // and its accessibility nodes settle before looking up the composer.
            inst.runOnMainSync {
                androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            }
            val baselineDeadline = SystemClock.uptimeMillis() + 10_000
            while ((keyboardTop() != null || !modelTabVisible()) &&
                SystemClock.uptimeMillis() < baselineDeadline) SystemClock.sleep(120)
            assertTrue("Pre-IME baseline (Arabic=$arabic, keyboardTop=${keyboardTop()}): navigation must be visible",
                keyboardTop() == null && modelTabVisible())
            Log.i("ComposerImeFixture", "Baseline ready (Arabic=$arabic)")
            val editableLabel = awaitText(inst, context.packageName, draft)
            val editable = generateSequence(editableLabel) { it.parent }.firstOrNull { it.isEditable }
                ?: find { it.isEditable && it.text?.toString() == draft }
                ?: error("Synthetic draft was not exposed as an editable field")
            tap(inst, editable, sync = false)
            val labels = if (arabic) listOf("إرسال", "إدخال صوتي", "إرفاق ملف أو صورة")
                else listOf("Send", "Voice input", "Attach file or image")
            val deadline = SystemClock.uptimeMillis() + 12_000
            var allAbove = false
            var lastGeometry = ""
            val minimumTargetPx = 48 * context.resources.displayMetrics.density
            while (SystemClock.uptimeMillis() < deadline) {
                val top = keyboardTop()
                val draftField = find { it.isEditable && it.text?.toString() == draft }
                val buttons = labels.map { label ->
                    val named = find { it.contentDescription?.toString() == label }
                    generateSequence(named) { it.parent }.firstOrNull {
                        it.packageName?.toString() == context.packageName && it.isVisibleToUser &&
                            it.isEnabled && it.isClickable
                    }
                }
                val nav = find { it.text?.toString() == models || it.contentDescription?.toString() == models }
                val controls = buttons + draftField
                val boundsByControl = controls.map { node -> node?.let { target -> Rect().also(target::getBoundsInScreen) } }
                lastGeometry = "keyboardTop=$top navigationVisible=${nav != null} bounds=$boundsByControl"
                val targetsLargeEnough = boundsByControl.take(labels.size).all {
                    it != null && it.width() + 2 >= minimumTargetPx && it.height() + 2 >= minimumTargetPx
                }
                if (top != null && nav == null && targetsLargeEnough && controls.all { node ->
                        val bounds = Rect()
                        node?.getBoundsInScreen(bounds)
                        node != null && !bounds.isEmpty && bounds.bottom <= top + 2
                    }) {
                    allAbove = true
                    break
                }
                SystemClock.sleep(150)
            }
            assertTrue("IME/48dp composer check (Arabic=$arabic): $lastGeometry", allAbove)
            Log.i("ComposerImeFixture", "Keyboard and composer verified (Arabic=$arabic): $lastGeometry")
            if (verifyPost != null) {
                val top = requireNotNull(keyboardTop()) { "IME closed before Send" }
                val label = labels.first()
                val named = find { it.contentDescription?.toString() == label }
                val send = generateSequence(named) { it.parent }.firstOrNull {
                    it.packageName?.toString() == context.packageName && it.isVisibleToUser &&
                        it.isClickable && it.isEnabled
                } ?: error("Localized Send control missing")
                val bounds = Rect().also(send::getBoundsInScreen)
                assertTrue("Send must be above the visible IME", !bounds.isEmpty && bounds.bottom <= top + 2)
                tap(inst, send, sync = false)
                verifyPost(draft)
                awaitText(inst, context.packageName, requireNotNull(replyMarker), waitForIdle = false)
                inst.runOnMainSync {
                    assertTrue("Sent draft was not cleared", checkNotNull(vm[0]).chatState.composerText.isBlank())
                }
                Log.i("ComposerImeSend", "SILENTEXEC_IME_SEND language=${if (arabic) "ar" else "en"}")
                return
            }
            captureComposerEvidence(inst, arabic, dark, "ime")
            assertTrue(inst.uiAutomation.performGlobalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            val hideDeadline = SystemClock.uptimeMillis() + 8_000
            while (keyboardTop() != null && SystemClock.uptimeMillis() < hideDeadline) SystemClock.sleep(100)
            assertEquals("Back should dismiss the keyboard", null, keyboardTop())
            awaitText(inst, context.packageName, models)
            inst.runOnMainSync { assertEquals(draft, checkNotNull(vm[0]).chatState.composerText) }
            awaitText(inst, context.packageName, draft)
            captureComposerEvidence(inst, arabic, dark, "restored")
            captureSecondaryScreens(inst, checkNotNull(vm[0]), arabic, dark)
        } finally {
            inst.runOnMainSync {
                vm[0]?.chatState?.composerText = ""
                activity.finish()
            }
        }
    }

    // This runs only in the opt-in instrumentation fixture, never against a real provider.
    private fun withComposerLoopback(
        context: android.content.Context,
        verify: (String, (String) -> Unit) -> Unit,
    ) {
        val settings = AppSettings(context)
        val previous = settings.inferenceSource
        val oldBase = settings.openAiApiBase
        val oldModel = settings.openAiApiModel
        val oldKey = settings.openAiApiKey
        val marker = "Synthetic keyboard send confirmed"
        val listener = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val exchange = java.util.concurrent.FutureTask(java.util.concurrent.Callable {
            listener.soTimeout = 35_000
            val body = listener.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = java.io.DataInputStream(socket.getInputStream().buffered())
                @Suppress("DEPRECATION")
                fun line() = input.readLine() ?: error("Incomplete fixture request")
                check(line().startsWith("POST /v1/chat/completions "))
                var size = -1
                repeat(64) {
                    val header = line()
                    if (header.isEmpty()) {
                        check(size in 1..65536)
                        val bytes = ByteArray(size)
                        input.readFully(bytes)
                        val response = "data: {\"choices\":[{\"delta\":{\"content\":\"$marker\"}}]}\n\ndata: [DONE]\n\n"
                        val payload = response.toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                                "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.US_ASCII))
                            write(payload)
                            flush()
                        }
                        return@use bytes.toString(Charsets.UTF_8)
                    }
                    check(!header.startsWith("Authorization:", ignoreCase = true))
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        size = header.substringAfter(':').trim().toInt()
                    }
                }
                error("Too many fixture request headers")
            }
            listener.soTimeout = 900
            try {
                listener.accept().use { error("Duplicate request from one physical tap") }
            } catch (_: java.net.SocketTimeoutException) {
                // Correct: one synthetic POST.
            }
            body
        })
        Thread(exchange, "composer-ime-fixture").apply { isDaemon = true; start() }
        try {
            settings.openAiApiBase = "http://127.0.0.1:${listener.localPort}/v1"
            settings.openAiApiModel = "synthetic-composer-ime"
            settings.openAiApiKey = ""
            settings.inferenceSource = InferenceSource.OPENAI_COMPAT
            verify(marker) { draft ->
                val body = org.json.JSONObject(exchange.get(9, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("synthetic-composer-ime", body.getString("model"))
                val messages = body.getJSONArray("messages")
                val user = messages.getJSONObject(messages.length() - 1)
                assertEquals("user", user.getString("role"))
                val content = user.get("content")
                val text = if (content is org.json.JSONArray) {
                    assertEquals(1, content.length())
                    val part = content.getJSONObject(0)
                    assertEquals("text", part.getString("type"))
                    part.getString("text")
                } else content as String
                assertEquals(draft, text)
            }
        } finally {
            listener.close()
            exchange.cancel(true)
            settings.inferenceSource = previous
            settings.openAiApiBase = oldBase
            settings.openAiApiModel = oldModel
            settings.openAiApiKey = oldKey
        }
    }

    private fun captureSecondaryScreens(
        inst: Instrumentation,
        vm: SilentExecSessionViewModel,
        arabic: Boolean,
        dark: Boolean
    ) {
        if (InstrumentationRegistry.getArguments().getString("captureUiEvidence") != "true") return
        val packageName = inst.targetContext.packageName
        inst.runOnMainSync { vm.uiState.activeTab = AgentTab.MODELS }
        awaitText(inst, packageName, if (arabic) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models")
        captureEvidence(inst, arabic, dark, "models")
        val memoryAll = if (arabic) "الذاكرة: الكل" else "Memory: All"
        val tier = com.silentexec.android.core.RamTier.ULTRA_LIGHT
        val tierLabel = if (arabic) tier.labelAr else tier.labelEn
        val memoryFiltered = if (arabic) "الذاكرة: $tierLabel" else "Memory: $tierLabel"
        tap(inst, awaitText(inst, packageName, memoryAll), sync = false)
        tap(inst, awaitText(inst, packageName, tierLabel), sync = false)
        tap(inst, awaitText(inst, packageName, memoryFiltered), sync = false)
        tap(inst, awaitText(inst, packageName, if (arabic) "كل فئات الذاكرة" else "All memory tiers"), sync = false)
        awaitText(inst, packageName, memoryAll)
        inst.runOnMainSync { vm.uiState.activeTab = AgentTab.SETTINGS }
        awaitText(inst, packageName, if (arabic) "وضع الوكيل" else "Agent mode")
        captureEvidence(inst, arabic, dark, "settings")
    }

    private fun captureComposerEvidence(inst: Instrumentation, arabic: Boolean, dark: Boolean, state: String) {
        captureEvidence(inst, arabic, dark, "composer-$state")
    }

    private fun captureEvidence(inst: Instrumentation, arabic: Boolean, dark: Boolean, stem: String) {
        if (InstrumentationRegistry.getArguments().getString("captureUiEvidence") != "true") return
        val screenshot = checkNotNull(inst.uiAutomation.takeScreenshot())
        try {
            val language = if (arabic) "ar" else "en"
            val themeSuffix = if (dark) "-dark" else ""
            File(inst.targetContext.filesDir, "$stem-$language$themeSuffix.png").outputStream().use {
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }
}

class ChatPermissionScaledUiTest {
    @Test
    fun arabicPermissionSetupCanBeSkippedWithLargerText() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val savedLanguage = prefs.getString(AppSettings.KEY_LANGUAGE, null)
        val savedLocale = AppCompatDelegate.getApplicationLocales()
        var activity: MainActivity? = null
        try {
            assertTrue(prefs.edit().putString(AppSettings.KEY_LANGUAGE, "ar").commit())
            inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ar")) }
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = launched
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                assertTrue("Expected enlarged Android font scale", launched.resources.configuration.fontScale >= 1.29f)
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = true
            }
            awaitText(inst, context.packageName, "مطلوب للتحكم بالشاشة")
            awaitText(inst, context.packageName, "ليس الآن")
            capturePermissionEvidence(inst, "permissions-arabic-130.png")
            tapPermissionSkip(inst, context.packageName, "ليس الآن", vm)

            // Exercise the visible navigation controls at the same system text scale.
            tap(inst, awaitText(inst, context.packageName, "النماذج"), sync = false)
            awaitText(inst, context.packageName, "النماذج المحلية (بدون إنترنت)")
            capturePermissionEvidence(inst, "models-arabic-130.png")
            tap(inst, awaitText(inst, context.packageName, "الإعدادات"), sync = false)
            awaitText(inst, context.packageName, "وضع الوكيل")
            capturePermissionEvidence(inst, "settings-arabic-130.png")

            // The permission button sits below the fold at this size. A real
            // touch scroll must make it accessible without switching tabs.
            fun findPermissionsButton(scrollForward: Boolean = false): AccessibilityNodeInfo {
                val label = awaitText(inst, context.packageName, "إدارة الأذونات", scrollForward = scrollForward)
                return checkNotNull(generateSequence(label) { it.parent }.firstOrNull {
                    it.packageName?.toString() == context.packageName && it.isClickable &&
                        it.isEnabled && it.isVisibleToUser
                }) { "No visible permission button after scrolling" }
            }

            // A completed input swipe can leave LazyColumn flinging briefly.
            // Resolve the hit target again until its screen coordinates settle.
            var permissionsButton = findPermissionsButton(scrollForward = true)
            var buttonBounds = Rect().also { permissionsButton.getBoundsInScreen(it) }
            var stableSamples = 0
            val scrollDeadline = SystemClock.uptimeMillis() + 3_000L
            while (stableSamples < 3 && SystemClock.uptimeMillis() < scrollDeadline) {
                SystemClock.sleep(120)
                permissionsButton = findPermissionsButton()
                val freshBounds = Rect().also { permissionsButton.getBoundsInScreen(it) }
                stableSamples = if (freshBounds == buttonBounds) stableSamples + 1 else 0
                buttonBounds = freshBounds
            }
            assertTrue("Permission button position did not settle after scrolling", stableSamples == 3)
            val minTarget = 48 * context.resources.displayMetrics.density
            assertTrue("Permission button must scroll fully into view", buttonBounds.height() >= minTarget - 1f)
            tap(inst, permissionsButton)
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertTrue("Tapping permissions did not open the hub", vm.uiState.showPermissionsHub)
            }
            awaitText(inst, context.packageName, "مركز الصلاحيات والجاهزية")
            awaitText(inst, context.packageName, "مطلوب للتحكم بالشاشة")
            tapPermissionSkip(inst, context.packageName, "ليس الآن", vm)
        } finally {
            inst.runOnMainSync { activity?.finish() }
            if (savedLanguage == null) {
                prefs.edit().remove(AppSettings.KEY_LANGUAGE).commit()
            } else {
                prefs.edit().putString(AppSettings.KEY_LANGUAGE, savedLanguage).commit()
            }
            inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(savedLocale) }
        }
    }
}

internal fun awaitUiFixtureOwner(inst: Instrumentation, activity: MainActivity) {
    val deadline = SystemClock.uptimeMillis() + 15_000
    while (SystemClock.uptimeMillis() < deadline) {
        var ready = false
        inst.runOnMainSync {
            ready = !activity.isDestroyed && !activity.isFinishing &&
                MainActivity.activeInstance === activity &&
                androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).contains(activity) &&
                ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].hasRuntimeAdmission()
        }
        if (ready) return
        SystemClock.sleep(100)
    }
    error("Fixture did not obtain the actual resumed runtime owner")
}

internal fun withFixtureLocale(inst: Instrumentation, language: String, block: () -> Unit) {
    val prefs = inst.targetContext.getSharedPreferences(AppSettings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
    val savedLanguage = prefs.getString(AppSettings.KEY_LANGUAGE, null)
    val savedLocales = AppCompatDelegate.getApplicationLocales()
    // UI-state flags affect layout direction and inline labels, not Android's
    // string resources. Set the persisted locale before MainActivity applies it.
    try {
        assertTrue(prefs.edit().putString(AppSettings.KEY_LANGUAGE, language).commit())
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }
        block()
    } finally {
        val restore = prefs.edit()
        if (savedLanguage == null) restore.remove(AppSettings.KEY_LANGUAGE)
        else restore.putString(AppSettings.KEY_LANGUAGE, savedLanguage)
        assertTrue(restore.commit())
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(savedLocales) }
    }
}

private fun capturePermissionEvidence(inst: Instrumentation, fileName: String) {
    // Opt in only on the isolated GitHub emulator. No recording on user devices.
    if (InstrumentationRegistry.getArguments().getString("captureUiEvidence") != "true") return
    inst.waitForIdleSync()
    SystemClock.sleep(400) // The bottom sheet entrance animation may still be settling.
    val screenshot = checkNotNull(inst.uiAutomation.takeScreenshot()) { "No emulator screenshot" }
    try {
        val file = File(inst.targetContext.filesDir, fileName)
        file.outputStream().use { output ->
            check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG write failed" }
        }
    } finally {
        screenshot.recycle()
    }
}

private fun tapPermissionSkip(
    inst: Instrumentation,
    packageName: String,
    label: String,
    vm: SilentExecSessionViewModel
) {
    fun isStillOpen(): Boolean {
        var open = true
        inst.runOnMainSync { open = vm.uiState.showPermissionsHub }
        return open
    }

    // The bottom-sheet position can change while the accessibility tree first appears.
    repeat(3) {
        if (!isStillOpen()) return@repeat
        val textNode = awaitText(inst, packageName, label)
        val target = generateSequence(textNode) { it.parent }.firstOrNull {
            it.packageName?.toString() == packageName && it.isClickable && it.isVisibleToUser
        } ?: textNode
        tap(inst, target)
        val deadline = SystemClock.uptimeMillis() + 900
        while (isStillOpen() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
    }
    inst.runOnMainSync {
        assertTrue("Skip should leave the permission hub", !vm.uiState.showPermissionsHub)
        assertTrue("Skip must not enable screen control", !vm.uiState.accessibilityEnabled)
    }
}

private fun tap(inst: Instrumentation, node: AccessibilityNodeInfo, sync: Boolean = true) {
    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    assertTrue("Control has no visible bounds", !bounds.isEmpty)
    val down = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
            bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try {
            assertTrue("Touch input was not delivered", inst.uiAutomation.injectInputEvent(event, sync))
        } finally {
            event.recycle()
        }
    }
}

// A text label can be on a child of the clickable Compose semantics node.
private fun awaitTextButton(inst: Instrumentation, packageName: String, label: String): AccessibilityNodeInfo {
    val named = awaitText(inst, packageName, label, waitForIdle = false, exactLabel = true)
    return generateSequence(named) { it.parent }.firstOrNull {
        it.packageName?.toString() == packageName && it.isClickable && it.isEnabled && it.isVisibleToUser
    } ?: throw AssertionError("No enabled, visible button for $label")
}

private fun awaitAction(inst: Instrumentation, packageName: String, label: String): AccessibilityNodeInfo =
    awaitText(inst, packageName, label, exactAction = true)

private fun awaitText(
    inst: Instrumentation,
    packageName: String,
    expected: String,
    exactAction: Boolean = false,
    waitForIdle: Boolean = !exactAction,
    scrollForward: Boolean = false,
    exactLabel: Boolean = false
): AccessibilityNodeInfo {
    val ui = inst.uiAutomation
    val until = SystemClock.uptimeMillis() + 12_000L
    var activePackage = "<no active window>"
    var matchingNode = false
    var inAppNodes = 0
    var nextScroll = SystemClock.uptimeMillis() + 600L
    var remainingScrolls = if (scrollForward) 5 else 0
    // Animated fixtures poll the visible target rather than waiting for global UI idle.
    if (waitForIdle) inst.waitForIdleSync()
    while (SystemClock.uptimeMillis() < until) {
        val root = ui.rootInActiveWindow
        if (root != null) {
            activePackage = root.packageName?.toString() ?: "<unknown>"
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            nodes.add(root)
            var observed = 0
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.packageName?.toString() == packageName) {
                    observed++
                    val description = node.contentDescription?.toString()
                    val matches = if (exactAction) {
                        node.isClickable && node.isEnabled && description == expected
                    } else if (exactLabel) {
                        node.text?.toString() == expected || description == expected
                    } else {
                        node.text?.toString()?.contains(expected) == true || description?.contains(expected) == true
                    }
                    if (matches) {
                        matchingNode = true
                        if (node.isVisibleToUser) return node
                    }
                }
                for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
            }
            inAppNodes = maxOf(inAppNodes, observed)
            if (remainingScrolls > 0 && activePackage == packageName &&
                SystemClock.uptimeMillis() >= nextScroll
            ) {
                val bounds = Rect()
                root.getBoundsInScreen(bounds)
                check(!bounds.isEmpty) { "Cannot scroll a window with empty bounds" }
                val x = bounds.centerX()
                val startY = bounds.top + bounds.height() * 78 / 100
                val endY = bounds.top + bounds.height() * 53 / 100
                android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    ui.executeShellCommand("input swipe $x $startY $x $endY 420")
                ).use { it.readBytes() }
                remainingScrolls--
                nextScroll = SystemClock.uptimeMillis() + 650L
            }
        }
        SystemClock.sleep(180)
    }
    throw AssertionError("Fixture not visible: $expected (package=$activePackage, nodes=$inAppNodes, match=$matchingNode)")
}
