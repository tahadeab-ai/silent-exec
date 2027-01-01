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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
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
import com.silentexec.android.ui.components.VoicePrimaryActionButton
import com.silentexec.android.ui.theme.SilentExecTheme
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceActionKind
import com.silentexec.android.voice.VoiceCaptureFence
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoiceUiState
import com.silentexec.android.voice.VoicePhase
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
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
                    controller.state.isOverlayOpen = true
                    controller.state.phase = VoicePhase.LISTENING
                    controller.state.liveTranscript = transcript
                    activity.setContent {
                        if (!closed.value) {
                            SilentExecTheme(ThemeMode.DARK, arabic.value) {
                                Box(Modifier.fillMaxWidth().height(400.dp)) {
                                    VoiceModeOverlay(controller, arabic.value) {
                                        controller.state.isOverlayOpen = false
                                        closed.value = true
                                    }
                                }
                            }
                        }
                    }
                }
                val minPx = 48 * activity.resources.displayMetrics.density
                fun action(label: String, footer: Boolean = false): AccessibilityNodeInfo {
                    // Central and footer controls now share the same action label.
                    // Disambiguate the icon description from the fixed footer text.
                    val named = awaitText(inst, context.packageName, label, waitForIdle = false,
                        exactLabel = true, exactLabelDescription = !footer)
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
                action("Finish recording", footer = true)
                action("Close")
                awaitText(inst, context.packageName, "Synthetic voice transcript.", waitForIdle = false)
                Log.i("VoiceOverlayFixture", "find AR actions")
                inst.runOnMainSync { arabic.value = true }
                val central = action("أنهِ التسجيل")
                val closeBounds = Rect().also(action("إغلاق")::getBoundsInScreen)
                val stopBounds = Rect().also(action("أنهِ التسجيل", footer = true)::getBoundsInScreen)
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
                fun findActionNow(label: String, footer: Boolean = false): AccessibilityNodeInfo? =
                    visibleNodes().asSequence().filter {
                        if (footer) it.text?.toString() == label else it.contentDescription?.toString() == label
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
                    val pinnedStop = findActionNow("أنهِ التسجيل", footer = true)?.let { Rect().also(it::getBoundsInScreen) }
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
                assertEquals(stopBounds, Rect().also(action("أنهِ التسجيل", footer = true)::getBoundsInScreen))
                inst.runOnMainSync {
                    assertEquals(transcript, checkNotNull(fixtureController).state.liveTranscript)
                    assertEquals(VoicePhase.LISTENING, checkNotNull(fixtureController).state.phase)
                }
                // This layout fixture does not own a platform capture token;
                // it must not claim Finish/terminal-recognition behavior.
                // Scroll back and retain both the central and fixed footer controls.
                repeat(6) {
                    if (findActionNow("أنهِ التسجيل") != null) return@repeat
                    val (backwardId, backwardNode) = scrollAction(forward = false)
                    if (backwardNode?.performAction(backwardId) != true) swipeBody(forward = false)
                    SystemClock.sleep(400)
                }
                action("أنهِ التسجيل")
                action("أنهِ التسجيل", footer = true)
                inst.runOnMainSync {
                    assertEquals(VoicePhase.LISTENING, checkNotNull(fixtureController).state.phase)
                }
                Log.i("VoiceOverlayFixture", "tap Close")
                // Reacquire exactly one current, visible, enabled Close control
                // from a complete bounded owned-window traversal. Do not use
                // the earlier scroll snapshot, an arbitrary first match, or
                // direct controller/semantic action invocation to close.
                val closeRoot = checkNotNull(inst.uiAutomation.rootInActiveWindow)
                assertEquals(context.packageName, closeRoot.packageName?.toString())
                val closeWindow = closeRoot.windowId
                assertTrue(closeWindow >= 0)
                val closeQueue = ArrayDeque<AccessibilityNodeInfo>()
                val closeMatches = mutableListOf<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>>()
                closeQueue.add(closeRoot)
                var closeVisited = 0
                while (closeQueue.isNotEmpty()) {
                    assertTrue("Close traversal exceeded its owned-window bound", ++closeVisited <= 512)
                    val n = closeQueue.removeFirst()
                    assertEquals(context.packageName, n.packageName?.toString())
                    assertEquals(closeWindow, n.windowId)
                    if (n.isVisibleToUser && n.contentDescription?.toString() == "إغلاق") {
                        val clickable = generateSequence(n) { it.parent }.take(40).firstOrNull {
                            it.packageName?.toString() == context.packageName && it.windowId == closeWindow &&
                                it.isVisibleToUser && it.isEnabled && it.isClickable
                        } ?: error("No current Close control")
                        closeMatches += n to clickable
                    }
                    val children = n.childCount
                    assertTrue("Close traversal exceeded its pending-node bound",
                        children in 0..512 && closeVisited + closeQueue.size + children <= 512)
                    repeat(children) { i -> closeQueue.add(checkNotNull(n.getChild(i))) }
                }
                assertEquals("Expected one current Close control", 1, closeMatches.size)
                val (closeLabel, closeNode) = closeMatches.single()
                assertTrue("Close label no longer current", closeLabel.refresh())
                assertEquals(context.packageName, closeLabel.packageName?.toString())
                assertEquals(closeWindow, closeLabel.windowId)
                assertTrue(closeLabel.isVisibleToUser && closeLabel.contentDescription?.toString() == "إغلاق")
                assertTrue("Close control no longer current", closeNode.refresh())
                assertEquals(closeNode, generateSequence(closeLabel) { it.parent }.take(40).firstOrNull {
                    it.packageName?.toString() == context.packageName && it.windowId == closeWindow &&
                        it.isVisibleToUser && it.isEnabled && it.isClickable
                })
                assertEquals(context.packageName, closeNode.packageName?.toString())
                assertEquals(closeWindow, closeNode.windowId)
                assertTrue(closeNode.isVisibleToUser && closeNode.isEnabled && closeNode.isClickable)
                val currentClose = Rect().also(closeNode::getBoundsInScreen)
                assertEquals(closeBounds, currentClose)
                assertTrue(currentClose.width() >= minPx - 1 && currentClose.height() >= minPx - 1)
                inst.runOnMainSync {
                    val controller = checkNotNull(fixtureController)
                    val ticket = controller.renderedAction()
                    assertTrue("Close requires the current visible fixture owner",
                        activity.hasWindowFocus() && !activity.isFinishing && !closed.value &&
                            controller.state.isOverlayOpen && controller.state.phase == VoicePhase.LISTENING)
                    assertEquals(VoiceActionKind.FINISH, ticket.kind)
                    assertTrue("Synthetic layout has no platform capture token", ticket.captureToken == null)
                    assertTrue("Close requires a current action generation", controller.isRenderedActionCurrent(ticket))
                }
                val currentRoot = checkNotNull(inst.uiAutomation.rootInActiveWindow)
                assertEquals(context.packageName, currentRoot.packageName?.toString())
                assertEquals(closeWindow, currentRoot.windowId)
                val down = SystemClock.uptimeMillis()
                for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind,
                        currentClose.exactCenterX(), currentClose.exactCenterY(), 0)
                    try {
                        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        assertTrue("Close touchscreen injection failed", inst.uiAutomation.injectInputEvent(event, true))
                    } finally { event.recycle() }
                }
                val closeDeadline = SystemClock.uptimeMillis() + 4_000
                var closedBeforeDeadline = false
                while (SystemClock.uptimeMillis() < closeDeadline) {
                    var closedNow = false
                    inst.runOnMainSync { closedNow = closed.value }
                    if (closedNow) {
                        closedBeforeDeadline = SystemClock.uptimeMillis() < closeDeadline
                        break
                    }
                    SystemClock.sleep(50)
                }
                inst.runOnMainSync {
                    assertTrue("Closing the overlay should remain possible", closedBeforeDeadline && closed.value)
                    val state = checkNotNull(fixtureController).state
                    assertEquals(false, state.isOverlayOpen)
                    assertEquals(VoicePhase.IDLE, state.phase)
                    assertEquals("", state.liveTranscript)
                }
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
                controller.state.isOverlayOpen = true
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
            val mic = awaitText(inst, context.packageName, "Start speaking", waitForIdle = false,
                exactLabel = true, exactLabelDescription = false)
            assertTrue("Unavailable provider must not expose an enabled microphone action",
                generateSequence(mic) { it.parent }.none { it.isClickable && it.isEnabled })
            inst.runOnMainSync { arabic.value = true }
            awaitText(inst, context.packageName, "فتح إعدادات الإدخال الصوتي", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "فتح إعدادات الإدخال الصوتي")
            awaitText(inst, context.packageName, "إعادة التحقق", waitForIdle = false, scrollForward = true)
            awaitTextButton(inst, context.packageName, "إعادة التحقق")
            val micAr = awaitText(inst, context.packageName, "ابدأ التحدث", waitForIdle = false,
                exactLabel = true, exactLabelDescription = false)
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

/** Actual Material pointer dispatch across recomposition. No recognizer or speech request. */
class VoiceActionGestureUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun centralActionDoesNotRetargetAnInProgressGesture() = verifyAction(compact = true)

    @Test fun footerActionDoesNotRetargetAnInProgressGesture() = verifyAction(compact = false)

    private fun verifyAction(compact: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val state = VoiceUiState()
        val capture = VoiceCaptureFence()
        val invocations = mutableListOf<VoiceActionKind>()
        val tag = "voice-action-gesture-fixture"
        lateinit var initial: Any
        lateinit var replacement: Any
        try {
            awaitUiFixtureOwner(inst, activity)
            inst.runOnMainSync {
                state.isOverlayOpen = true
                initial = capture.start()
                state.phase = VoicePhase.LISTENING
                activity.setContent {
                    MaterialTheme {
                        // Read RMS in the same composition that obtains a new
                        // ticket object. A stable action identity must retain
                        // the node even when this unrelated field recomposes.
                        val amplitude = state.rmsAmplitude
                        val ticket = state.renderedAction(capture.activeToken())
                        Column(Modifier.fillMaxSize().statusBarsPadding().padding(24.dp)) {
                            Text("RMS $amplitude")
                            VoicePrimaryActionButton(
                                ticket = ticket,
                                enabled = ticket.kind == VoiceActionKind.FINISH ||
                                    ticket.kind == VoiceActionKind.CANCEL,
                                isArabic = false,
                                compact = compact,
                                modifier = (if (compact) Modifier.size(56.dp)
                                    else Modifier.fillMaxWidth().height(48.dp)).testTag(tag),
                                onAction = { dispatched ->
                                    // Record delivery itself, not only admission.
                                    invocations += dispatched.kind
                                    if (state.acceptsRenderedAction(dispatched, capture.activeToken())) {
                                        when (dispatched.kind) {
                                            VoiceActionKind.FINISH -> {
                                                check(capture.beginFinalization(checkNotNull(capture.activeToken())))
                                                state.phase = VoicePhase.FINALIZING
                                            }
                                            VoiceActionKind.CANCEL -> {
                                                capture.cancel()
                                                state.phase = VoicePhase.IDLE
                                            }
                                            else -> error("Unexpected fixture action")
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
            fun action(label: String) = compose.onNode(hasTestTag(tag) and
                (if (compact) hasContentDescription(label) else hasText(label)))
            val finish = action("Finish recording").assertIsDisplayed().assertIsEnabled()
            val before = finish.getBoundsInRoot()
            finish.performTouchInput { down(center) }
            compose.runOnIdle {
                assertTrue(invocations.isEmpty())
                // Synthetic platform end-of-speech, not a touch or real mic.
                assertTrue(capture.beginFinalization(initial))
                state.phase = VoicePhase.FINALIZING
            }
            val cancel = action("Cancel dictation").assertIsDisplayed().assertIsEnabled()
            assertEquals(before, cancel.getBoundsInRoot())
            // Complete the original gesture only after observing recomposition.
            // The same screen coordinates are deliberately retained.
            cancel.performTouchInput { up() }
            compose.runOnIdle {
                assertTrue("Old press must not dispatch the newly rendered action", invocations.isEmpty())
                assertTrue(capture.isFinalizing(initial))
            }
            action("Cancel dictation").performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(listOf(VoiceActionKind.CANCEL), invocations)
                assertEquals(VoicePhase.IDLE, state.phase)
                assertTrue(!capture.isCurrent(initial))
                replacement = capture.start()
                state.phase = VoicePhase.LISTENING
            }

            val stableFinish = action("Finish recording").assertIsDisplayed().assertIsEnabled()
            val stableBounds = stableFinish.getBoundsInRoot()
            stableFinish.performTouchInput { down(center) }
            compose.runOnIdle {
                state.rmsAmplitude = 0.75f
            }
            compose.onNode(hasText("RMS 0.75")).assertIsDisplayed()
            val recomposedFinish = action("Finish recording").assertIsDisplayed().assertIsEnabled()
            assertEquals(stableBounds, recomposedFinish.getBoundsInRoot())
            recomposedFinish.performTouchInput { up() }
            compose.runOnIdle {
                assertEquals(listOf(VoiceActionKind.CANCEL, VoiceActionKind.FINISH), invocations)
                assertTrue(capture.isFinalizing(replacement))
                assertEquals(VoicePhase.FINALIZING, state.phase)
                assertTrue(capture.finish(replacement))
                state.phase = VoicePhase.IDLE
            }
        } finally {
            inst.runOnMainSync {
                capture.cancel()
                state.isOverlayOpen = false
                activity.finish()
            }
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
            tap(inst, awaitTextButton(inst, context.packageName, "Review saved Agent task"))
            inst.runOnMainSync {
                assertEquals(AgentTab.AGENT, vm.uiState.activeTab)
                assertTrue(vm.chatState.isAgentMode)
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
            assertTrue("Draft must be editable in the visible Agent composer before Resume",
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
            assertTrue("Permission rejection must retain the visible editable Agent draft",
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
            // The terminal trace is committed before Compose publishes the new
            // recovery controls. Observe the real enabled button, not merely
            // the first visible (possibly stale) label, until the UI settles.
            val recoveryDeadline = SystemClock.uptimeMillis() + 12_000L
            val recoveryUi = inst.uiAutomation
            fun ownsIdleRecovery(): Boolean {
                var owned = false
                inst.runOnMainSync {
                    assertEquals("Recovery must retain its checkpoint", saved, vm.uiState.resumableTask)
                    assertEquals("Recovery must remain on Agent", AgentTab.AGENT, vm.uiState.activeTab)
                    assertTrue("Recovery must remain idle", !vm.uiState.isRunning)
                    assertEquals("Recovery must retain the editable draft", draft, vm.chatState.composerText)
                    assertTrue("Recovery must not enable screen control",
                        com.silentexec.android.exec.SilentExecAccessibilityService.get() == null)
                    owned = !started.isDestroyed && !started.isFinishing &&
                        MainActivity.activeInstance === started && started.hasWindowFocus() &&
                        vm.hasRuntimeAdmission()
                }
                assertEquals("Recovery must retain the durable checkpoint", saved, TaskStateStore.load(context))
                return owned
            }
            fun freshResumeTarget(): Pair<Int, Rect>? {
                if (!ownsIdleRecovery()) return null
                val root = recoveryUi.rootInActiveWindow ?: return null
                if (!root.refresh() || root.packageName?.toString() != context.packageName) return null
                val windowId = root.windowId
                val window = Rect().also(root::getBoundsInScreen)
                if (window.isEmpty) return null
                fun sameWindow(node: AccessibilityNodeInfo): Boolean =
                    node.packageName?.toString() == context.packageName && node.windowId == windowId
                fun enabledAction(node: AccessibilityNodeInfo): Boolean =
                    sameWindow(node) && node.isVisibleToUser && node.isEnabled && node.isClickable &&
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                val targets = linkedSetOf<AccessibilityNodeInfo>()
                nodes.add(root)
                var observed = 0
                while (nodes.isNotEmpty() && observed < 512 &&
                    SystemClock.uptimeMillis() < recoveryDeadline) {
                    val node = nodes.removeFirst()
                    observed++
                    if (!sameWindow(node) || !node.refresh() || !sameWindow(node)) return null
                    if (node.isVisibleToUser &&
                        (node.text?.toString() == "Resume" || node.contentDescription?.toString() == "Resume")) {
                        generateSequence(node) { it.parent }.take(16).firstOrNull {
                            sameWindow(it) && it.refresh() && enabledAction(it)
                        }?.let(targets::add)
                    }
                    for (i in 0 until node.childCount) {
                        nodes.add(node.getChild(i) ?: return null)
                    }
                }
                if (nodes.isNotEmpty()) return null
                val target = targets.singleOrNull() ?: return null
                if (!target.refresh() || !enabledAction(target)) return null
                val bounds = Rect().also(target::getBoundsInScreen)
                if (bounds.isEmpty || !window.contains(bounds)) return null
                val current = recoveryUi.rootInActiveWindow ?: return null
                if (!current.refresh() || !sameWindow(current) ||
                    Rect().also(current::getBoundsInScreen) != window || !ownsIdleRecovery()) return null
                return windowId to bounds
            }
            var previousResume: Pair<Int, Rect>? = null
            var resumeReady = false
            while (SystemClock.uptimeMillis() < recoveryDeadline) {
                val current = freshResumeTarget()
                if (current != null && current == previousResume &&
                    SystemClock.uptimeMillis() < recoveryDeadline) {
                    resumeReady = true
                    break
                }
                previousResume = current
                SystemClock.sleep(100)
            }
            assertTrue("Resume must become a uniquely visible enabled owned action after model failure", resumeReady)

            // An intervening save must not turn a tap on the old banner into a
            // dismissal of the new task. Refresh the banner, then dismiss it explicitly.
            fun phase(value: String) = inst.sendStatus(2, Bundle().apply {
                putString("checkpoint_fixture_phase", value)
            })
            fun assertShown(expected: PersistedTaskState) {
                awaitUiFixtureOwner(inst, started)
                inst.runOnMainSync {
                    assertEquals(expected, vm.uiState.resumableTask)
                    assertEquals(AgentTab.AGENT, vm.uiState.activeTab)
                    assertTrue("Dismiss requires owned, idle, focused Agent", !vm.uiState.isRunning &&
                        started.hasWindowFocus())
                }
            }
            fun dismissByTouch(expected: PersistedTaskState, marker: String) {
                assertShown(expected)
                awaitText(inst, context.packageName, expected.goal, waitForIdle = false, exactLabel = true)
                fun bounds(): Rect {
                    val control = awaitAction(inst, context.packageName, "Dismiss interrupted task")
                    assertTrue(control.isVisibleToUser && control.isEnabled && control.isClickable &&
                        control.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    val target = Rect().also { control.getBoundsInScreen(it) }
                    val root = checkNotNull(inst.uiAutomation.rootInActiveWindow)
                    assertEquals(context.packageName, root.packageName?.toString())
                    val window = Rect().also { root.getBoundsInScreen(it) }
                    assertTrue("Dismiss bounds must be nonempty and owned by the active app",
                        !target.isEmpty && !window.isEmpty && window.contains(target))
                    return target
                }
                // Read the real control again before injecting one sequence.
                // No duplicate tap, generated-coordinate fallback, or direct callback.
                val prior = bounds()
                SystemClock.sleep(100)
                val target = bounds()
                assertEquals("Dismiss target moved before the physical input", prior, target)
                assertShown(expected)
                val pointer = arrayOf(MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                })
                val coords = arrayOf(MotionEvent.PointerCoords().apply {
                    x = target.exactCenterX()
                    y = target.exactCenterY()
                    pressure = 1f
                    size = 1f
                })
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        1, pointer, coords, 0, 0, 1f, 1f, 0, 0,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try {
                        assertEquals(android.view.InputDevice.SOURCE_TOUCHSCREEN, motion.source)
                        assertEquals(MotionEvent.TOOL_TYPE_FINGER, motion.getToolType(0))
                        assertTrue("Physical Dismiss input was not delivered",
                            inst.uiAutomation.injectInputEvent(motion, true))
                    } finally {
                        motion.recycle()
                    }
                }
                phase(marker)
            }
            fun awaitCheckpointViews(expected: PersistedTaskState?, marker: String) {
                val until = SystemClock.uptimeMillis() + 12_000L
                var ui: PersistedTaskState? = null
                var durable: PersistedTaskState? = null
                var running = true
                do {
                    inst.runOnMainSync {
                        ui = vm.uiState.resumableTask
                        running = vm.uiState.isRunning
                    }
                    durable = TaskStateStore.load(context)
                    if (ui == expected && durable == expected && !running) break
                    SystemClock.sleep(100)
                } while (SystemClock.uptimeMillis() < until)
                phase("${marker}_ui_matches=${ui == expected}_durable_matches=${durable == expected}_idle=${!running}")
                assertEquals("Dismiss must update the owned UI checkpoint", expected, ui)
                assertEquals("Dismiss must preserve or retire the exact durable checkpoint", expected, durable)
                assertTrue("Dismiss must not start the agent", !running)
            }
            phase("missing_model_failure_checkpoint_retained")
            assertShown(saved)
            awaitText(inst, context.packageName, goal, waitForIdle = false, exactLabel = true)
            val replacementGoal = "Newer synthetic checkpoint"
            val replacement = PersistedTaskState(
                replacementGoal, AgentWorkingMemory(replacementGoal), checkpointId = "replacement"
            )
            assertTrue("Intervening checkpoint save was not acknowledged", TaskStateStore.save(context, replacement))
            assertEquals("Replacement must be durable before stale Dismiss", replacement, TaskStateStore.load(context))
            assertShown(saved)
            phase("replacement_durable_old_ui_owned")
            dismissByTouch(saved, "stale_dismiss_touchscreen_finger_injected")
            awaitCheckpointViews(replacement, "stale_dismiss_checkpoint")
            awaitText(inst, context.packageName, replacementGoal, waitForIdle = false)
            phase("replacement_visible_and_retained")
            assertEquals("Stale Dismiss must not erase the replacement", replacement, TaskStateStore.load(context))
            dismissByTouch(replacement, "replacement_dismiss_touchscreen_finger_injected")
            awaitCheckpointViews(null, "replacement_dismiss_checkpoint")
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.executionMode = oldExecutionMode
            if (oldTask == null) TaskStateStore.clear(context) else TaskStateStore.save(context, oldTask)
        }
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 30)
    @Test
    fun workspaceDisclosuresExposeBilingualStateOnActionOwner() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val taskExpanded = mutableStateOf(false)
        val missionExpanded = mutableStateOf(false)
        val toggles = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        androidx.compose.foundation.layout.Column(Modifier.statusBarsPadding()) {
                            com.silentexec.android.ui.screens.AgentWorkspaceDisclosure(
                                label = if (arabic.value) "إعدادات المهمة" else "Task controls",
                                expanded = taskExpanded.value,
                                isArabic = arabic.value,
                                onToggle = { taskExpanded.value = !taskExpanded.value; toggles.incrementAndGet() }
                            )
                            com.silentexec.android.ui.screens.AgentWorkspaceDisclosure(
                                label = if (arabic.value) "آخر مهمة" else "Last mission",
                                expanded = missionExpanded.value,
                                isArabic = arabic.value,
                                onToggle = { missionExpanded.value = !missionExpanded.value; toggles.incrementAndGet() }
                            )
                        }
                    }
                }
            }
            val minPixels = (48 * activity.resources.displayMetrics.density).toInt()
            fun awaitDisclosure(label: String, expected: String): AccessibilityNodeInfo {
                val deadline = SystemClock.uptimeMillis() + 12_000L
                var previous: Rect? = null
                while (SystemClock.uptimeMillis() < deadline) {
                    val candidate = awaitAction(inst, context.packageName, label)
                    val root = inst.uiAutomation.rootInActiveWindow
                    if (root != null && root.packageName?.toString() == context.packageName &&
                        candidate.refresh() && candidate.windowId == root.windowId &&
                        candidate.packageName?.toString() == context.packageName &&
                        candidate.contentDescription?.toString() == label &&
                        candidate.className?.toString() == "android.widget.Button" &&
                        candidate.isVisibleToUser && candidate.isEnabled && candidate.isClickable &&
                        candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } &&
                        candidate.stateDescription?.toString() == expected) {
                        val hit = Rect().also(candidate::getBoundsInScreen)
                        val window = Rect().also(root::getBoundsInScreen)
                        if (window.contains(hit) && hit.width() >= minPixels && hit.height() >= minPixels) {
                            if (previous == hit) return candidate
                            previous = hit
                        } else previous = null
                    } else previous = null
                    SystemClock.sleep(100)
                }
                throw AssertionError("Disclosure must expose an owned enabled Button with state: $label / $expected")
            }
            for (ar in listOf(false, true)) {
                inst.runOnMainSync { arabic.value = ar }
                val task = if (ar) "إعدادات المهمة" else "Task controls"
                val mission = if (ar) "آخر مهمة" else "Last mission"
                val collapsed = if (ar) "مغلق" else "Collapsed"
                val expanded = if (ar) "مفتوح" else "Expanded"
                val before = toggles.get()
                for ((label, other) in listOf(task to mission, mission to task)) {
                    awaitDisclosure(other, collapsed)
                    tap(inst, awaitDisclosure(label, collapsed))
                    awaitDisclosure(label, expanded)
                    awaitDisclosure(other, collapsed)
                    tap(inst, awaitDisclosure(label, expanded))
                    awaitDisclosure(label, collapsed)
                    awaitDisclosure(other, collapsed)
                    inst.sendStatus(2, Bundle().apply {
                        putString("workspace_disclosure", "${if (ar) "ar" else "en"}:${if (label == task) "task" else "mission"}")
                    })
                }
                assertEquals(before + 4, toggles.get())
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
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
        val callbacks = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            awaitUiFixtureOwner(inst, activity)
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        com.silentexec.android.ui.screens.EmptyChatStarterGrid(arabic.value) {
                            draft.set(it)
                            callbacks.incrementAndGet()
                        }
                    }
                }
            }
            val minPx = (48 * activity.resources.displayMetrics.density).toInt()
            fun stableStarter(label: String): AccessibilityNodeInfo {
                val deadline = SystemClock.uptimeMillis() + 12_000L
                var previous: Pair<Int, Rect>? = null
                while (SystemClock.uptimeMillis() < deadline) {
                    val target = awaitTextButton(inst, context.packageName, label)
                    val root = inst.uiAutomation.rootInActiveWindow
                    var focused = false
                    inst.runOnMainSync {
                        focused = MainActivity.activeInstance === activity && !activity.isFinishing &&
                            !activity.isDestroyed && activity.hasWindowFocus()
                    }
                    if (focused && root != null && root.packageName?.toString() == context.packageName &&
                        target.refresh() && target.windowId == root.windowId &&
                        target.packageName?.toString() == context.packageName && target.isClickable &&
                        target.isEnabled && target.isVisibleToUser &&
                        target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                        val hit = Rect().also(target::getBoundsInScreen)
                        val window = Rect().also(root::getBoundsInScreen)
                        val current = target.windowId to hit
                        if (window.contains(hit) && hit.width() >= minPx && hit.height() >= minPx) {
                            if (previous == current) return target
                            previous = current
                        } else previous = null
                    } else previous = null
                    SystemClock.sleep(100)
                }
                throw AssertionError("Image starter action unavailable: $label")
            }
            val cases = listOf(
                Triple(false, "Read image text",
                    "Summarize the extracted text from my attached image. If no text was extracted, tell me."),
                Triple(true, "قراءة نص صورة",
                    "لخّص النص المستخرج من الصورة المرفقة. إذا لم يُستخرج نص، أخبرني.")
            )
            for ((ar, label, expected) in cases) {
                inst.runOnMainSync { arabic.value = ar; draft.set("") }
                val before = callbacks.get()
                tap(inst, stableStarter(label))
                val deadline = SystemClock.uptimeMillis() + 5_000L
                while (callbacks.get() == before && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(50)
                }
                inst.waitForIdleSync()
                assertEquals("Exactly one physical image starter callback", before + 1, callbacks.get())
                assertEquals("Image starter must retain the complete localized OCR prompt", expected, draft.get())
                inst.sendStatus(2, Bundle().apply {
                    putString("image_starter_physical", if (ar) "ar" else "en")
                })
            }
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
                // Settings now uses category navigation. Verify Agent mode is still
                // discoverable, then navigate to the live runtime readouts as a user.
                tap(inst, awaitTextButton(inst, context.packageName, "Agent behavior"))
                awaitText(inst, context.packageName, "Agent mode")
                tap(inst, awaitAction(inst, context.packageName, "Back"))
                tap(inst, awaitTextButton(inst, context.packageName, "Chat & model"))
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
        // Capture the actual entry page, not an automatically expanded detail.
        awaitText(inst, packageName, if (arabic) "المظهر" else "Appearance", exactLabel = true)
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
            awaitText(inst, context.packageName, "المظهر", exactLabel = true)
            capturePermissionEvidence(inst, "settings-arabic-130.png")

            // Open the permission category through an actual touch target.
            val categoryLabel = awaitText(inst, context.packageName, "الأذونات والمهارات",
                scrollForward = true, exactLabel = true)
            val category = checkNotNull(generateSequence(categoryLabel) { it.parent }.firstOrNull {
                it.packageName?.toString() == context.packageName && it.isClickable &&
                    it.isEnabled && it.isVisibleToUser
            })
            val categoryBounds = Rect().also { category.getBoundsInScreen(it) }
            assertTrue("Permission category must be fully accessible", categoryBounds.height() >=
                48 * context.resources.displayMetrics.density - 1f)
            tap(inst, category)
            awaitText(inst, context.packageName, "أذونات الميزات")
            inst.runOnMainSync { assertTrue("Opening category must not open the permission hub", !vm.uiState.showPermissionsHub) }

            // Reach the permission button with a real touch scroll if needed,
            // without switching tabs.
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

/**
 * Real shell fixture: only synthetic local data, no model, no Accessibility
 * grant, no remote provider and no actual external action. The synthetic
 * running engine is installed solely for the Stop ownership assertion.
 */
/**
 * Immutable values captured during each complete owned-root traversal.
 * No AccessibilityNodeInfo handle is retained here. A scroll movement proof
 * requires two matching independent traversals on the pinned viewport; other
 * target checks retain their original live-handle and stability fences.
 */
private data class AgentCapturedBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val empty: Boolean get() = left >= right || top >= bottom
    fun contains(other: AgentCapturedBounds): Boolean = !other.empty &&
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom
    fun intersects(other: AgentCapturedBounds): Boolean = !empty && !other.empty &&
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
}
private fun Rect.agentCapturedBounds(): AgentCapturedBounds = AgentCapturedBounds(left, top, right, bottom)

private data class AgentCapturedNode(
    val parentIndex: Int,
    val childCount: Int,
    val windowId: Int,
    val packageName: String,
    val viewId: String?,
    val text: String?,
    val description: String?,
    val visible: Boolean,
    val area: AgentCapturedBounds
)

private fun matchingAgentCaptures(
    first: List<AgentCapturedNode>,
    second: List<AgentCapturedNode>
): Boolean = first.isNotEmpty() && first == second

// Strict physical-pixel minimum, shared by every fixture touch gate.
private fun agentFixtureTouchPx(density: Float): Int =
    kotlin.math.ceil(48.0 * density).toInt()

private enum class AgentPinnedTargetDecision { CONFIRM_VISIBLE, SCROLL, BLOCKED }

private fun pinnedAgentTargetDecision(
    viewport: AgentCapturedBounds,
    target: AgentCapturedBounds?,
    minTouchPx: Int,
    scrollable: Boolean
): AgentPinnedTargetDecision {
    check(minTouchPx >= 0)
    if (target != null && viewport.contains(target) &&
        target.right - target.left >= minTouchPx && target.bottom - target.top >= minTouchPx) {
        return AgentPinnedTargetDecision.CONFIRM_VISIBLE
    }
    return if (scrollable) AgentPinnedTargetDecision.SCROLL else AgentPinnedTargetDecision.BLOCKED
}

private fun immutableAgentScrollSignature(
    captured: List<AgentCapturedNode>,
    windowId: Int,
    packageName: String,
    root: AgentCapturedBounds,
    viewportIndex: Int,
    pinnedViewport: AgentCapturedBounds
): List<String> {
    check(captured.isNotEmpty() && captured.size <= 512) { "Invalid complete Agent descriptor budget" }
    check(!root.empty && captured.first().parentIndex == -1 && captured.first().area == root) {
        "Invalid Agent descriptor root"
    }
    val actualChildren = IntArray(captured.size)
    captured.forEachIndexed { index, node ->
        check(node.windowId == windowId && node.packageName == packageName) {
            "Agent descriptor left owned window"
        }
        check(if (index == 0) node.parentIndex == -1 else node.parentIndex in 0 until index) {
            "Agent descriptor has invalid parent membership"
        }
        check(node.childCount in 0..512) { "Invalid Agent descriptor declared child count" }
        if (index > 0) actualChildren[node.parentIndex]++
    }
    captured.forEachIndexed { index, node ->
        check(node.childCount == actualChildren[index]) { "Incomplete Agent descriptor membership" }
    }
    check(viewportIndex in 1 until captured.size) { "Missing exact Agent descriptor viewport" }
    val viewport = captured[viewportIndex]
    check(viewport.viewId == "silentexec_agent_workspace_scroll" && viewport.visible &&
        viewport.area == pinnedViewport && root.contains(viewport.area)) {
        "Agent descriptor viewport no longer matches pin"
    }
    fun isDescendant(index: Int): Boolean {
        var parent = captured[index].parentIndex
        while (parent >= 0) {
            if (parent == viewportIndex) return true
            parent = captured[parent].parentIndex
        }
        return false
    }
    val evidence = captured.indices.filter { index ->
        val node = captured[index]
        isDescendant(index) && node.visible && root.contains(node.area) && pinnedViewport.intersects(node.area)
    }.map { index ->
        val node = captured[index]
        "${node.viewId}|${node.text}|${node.description}|${node.area}"
    }
    check(evidence.isNotEmpty()) { "No visible content evidence in tagged Agent scroll descriptor" }
    return evidence.sorted()
}

/** Pure membership and ownership checks for the immutable movement proof. */
class AgentScrollDescriptorTest {
    private val root = AgentCapturedBounds(0, 0, 480, 420)
    private val viewport = AgentCapturedBounds(0, 128, 480, 279)
    private val pkg = "synthetic.fixture"
    private val window = 17
    private fun item(parent: Int, label: String?, area: AgentCapturedBounds,
                     tag: String? = null, visible: Boolean = true, childCount: Int = 0): AgentCapturedNode =
        AgentCapturedNode(parent, childCount, window, pkg, tag, label, null, visible, area)

    private fun sample(): List<AgentCapturedNode> = listOf(
        item(-1, "root", root, childCount = 2),
        item(0, null, viewport, tag = "silentexec_agent_workspace_scroll", childCount = 3),
        item(0, "unrelated sibling", AgentCapturedBounds(12, 134, 200, 182)),
        item(1, "model", AgentCapturedBounds(16, 136, 464, 184), childCount = 1),
        item(3, "nested model label", AgentCapturedBounds(28, 144, 180, 168)),
        item(1, "outside", AgentCapturedBounds(16, 280, 464, 328)),
        item(1, "invisible", AgentCapturedBounds(16, 200, 464, 248), visible = false)
    )

    private fun sig(nodes: List<AgentCapturedNode> = sample(), pin: AgentCapturedBounds = viewport): List<String> =
        immutableAgentScrollSignature(nodes, window, pkg, root, 1, pin)

    @Test
    fun includesOnlyVisibleViewportDescendantsAndDetectsMotion() {
        val before = sig()
        assertEquals(2, before.size)
        assertTrue(before.any { it.contains("|model|") })
        assertTrue(before.any { it.contains("|nested model label|") })
        assertTrue(before.none { it.contains("unrelated sibling") || it.contains("|outside|") || it.contains("|invisible|") })
        val moved = sample().toMutableList()
        moved[3] = moved[3].copy(area = AgentCapturedBounds(16, 148, 464, 196))
        assertTrue(sig(moved) != before)
    }

    @Test
    fun matchingTraversalsRejectTornDescendantState() {
        val before = sample()
        assertTrue(matchingAgentCaptures(before, sample()))
        assertTrue(!matchingAgentCaptures(emptyList(), emptyList()))
        assertTrue(!matchingAgentCaptures(before, before.dropLast(1)))
        val moved = before.toMutableList()
        moved[3] = moved[3].copy(area = AgentCapturedBounds(16, 148, 464, 196))
        assertTrue(!matchingAgentCaptures(before, moved))
        moved[3] = before[3].copy(visible = false)
        assertTrue(!matchingAgentCaptures(before, moved))
        moved[3] = before[3].copy(text = "changed descendant")
        assertTrue(!matchingAgentCaptures(before, moved))
    }

    @Test
    fun pinnedVisibleTargetDoesNotRequireScrollingButClippedOrMissingTargetDoes() {
        val full = AgentCapturedBounds(16, 136, 464, 184)
        val clipped = AgentCapturedBounds(16, 246, 464, 294)
        val undersized = AgentCapturedBounds(16, 136, 464, 183)
        for (scrollable in listOf(false, true)) {
            assertEquals(AgentPinnedTargetDecision.CONFIRM_VISIBLE,
                pinnedAgentTargetDecision(viewport, full, 48, scrollable))
            val missingDecision = if (scrollable) AgentPinnedTargetDecision.SCROLL else AgentPinnedTargetDecision.BLOCKED
            for (target in listOf(null, clipped, undersized, AgentCapturedBounds(16, 136, 16, 184))) {
                assertEquals(missingDecision, pinnedAgentTargetDecision(viewport, target, 48, scrollable))
            }
        }
    }

    @Test
    fun fractionalDensityUsesStrictSharedTouchMinimum() {
        assertEquals(48, agentFixtureTouchPx(1.0f))
        assertEquals(53, agentFixtureTouchPx(1.1f))
        assertEquals(63, agentFixtureTouchPx(1.3f))
        assertEquals(96, agentFixtureTouchPx(2.0f))
    }

    @Test
    fun invalidOwnerMembershipOrViewportNeverProducesEvidence() {
        fun rejects(index: Int, replacement: AgentCapturedNode) {
            val invalid = sample().toMutableList()
            invalid[index] = replacement
            assertTrue(runCatching { sig(invalid) }.isFailure)
        }
        val nodes = sample()
        rejects(2, nodes[2].copy(windowId = 999))
        rejects(2, nodes[2].copy(packageName = "foreign.fixture"))
        rejects(3, nodes[3].copy(parentIndex = 3))
        rejects(2, nodes[2].copy(parentIndex = -1))
        rejects(0, nodes[0].copy(parentIndex = 0))
        rejects(1, nodes[1].copy(viewId = "other_scroll_surface"))
        rejects(1, nodes[1].copy(childCount = 4))
        assertTrue(runCatching { sig(nodes.dropLast(1)) }.isFailure)
        assertTrue(runCatching { sig(pin = AgentCapturedBounds(0, 129, 480, 279)) }.isFailure)
        val hidden = nodes.map { if (it.parentIndex >= 1) it.copy(visible = false) else it }
        assertTrue(runCatching { sig(hidden) }.isFailure)
        assertTrue(runCatching { sig(List(513) { nodes.first() }) }.isFailure)
    }
}

class AgentWorkspaceUiTest {
    // Real activity is launched by the existing process/locale fixture.
    @get:Rule
    val composeRule = createEmptyComposeRule()
    private var fixtureActivity: MainActivity? = null
    private var fixtureVm: SilentExecSessionViewModel? = null
    private data class ActiveWindow(
        val id: Int,
        val area: Rect,
        val packageName: String,
        val nodes: List<AccessibilityNodeInfo>,
        val captured: List<AgentCapturedNode>
    )
    private data class AgentViewportPin(val windowId: Int, val windowArea: Rect, val viewport: Rect)
    private data class Target(
        val window: Int,
        val area: Rect,
        val match: (AccessibilityNodeInfo) -> Boolean,
        val actionable: Boolean,
        val viewport: Rect? = null,
        val minTouchPx: Int = 0,
        val requiredCompactLabel: String? = null,
        val pinnedWindowArea: Rect? = null,
        val settledModalTouchFallback: Boolean = false
    )
    @Test
    fun separatedAgentWorkspacePreservesDraftAndDoesNotExecuteOnNavigation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldMode = settings.executionMode
        val oldOnboarding = settings.onboardingReadinessShown
        val automation = inst.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val dark = InstrumentationRegistry.getArguments().getString("workspaceTheme") == "dark"
        val expectedScale = InstrumentationRegistry.getArguments().getString("expectFontScale")?.toFloatOrNull()
        val expectedCompactIme = InstrumentationRegistry.getArguments().getString("expectCompactIme")?.toBooleanStrictOrNull()
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE
            settings.activeModelFile = "workspace-fixture-missing-${java.util.UUID.randomUUID()}.gguf"
            settings.onboardingReadinessShown = true
            check(TaskStateStore.load(ctx) == null) { "Expected an isolated emulator without a saved task" }
            assertOffline(inst)
            val representativeLocale = InstrumentationRegistry.getArguments().getString("workspaceRepresentativeLocale")
            // Ordinary instrumentation discovery keeps both languages. The
            // explicit bounded CI representative is permitted only on tall windows.
            val languages = if (representativeLocale == null) listOf("en", "ar") else {
                check(expectedCompactIme == false && expectedScale == 1f &&
                    representativeLocale == (if (dark) "ar" else "en"))
                listOf(representativeLocale)
            }
            for (language in languages) withFixtureLocale(inst, language) {
                val ar = language == "ar"
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                fixtureActivity = activity
                lateinit var vm: SilentExecSessionViewModel
                var vmReady = false
                var originalStateCaptured = false
                val draft = if (ar) "اقرأ عنوان شاشة الاختبار المحلية" else "Read the local fixture screen label"
                val fixtureGoal = "Isolated stop fixture $language"
                val chatText = "Synthetic chat history $language"
                lateinit var originalMessages: List<ChatMessage>
                lateinit var originalAttachments: List<ChatAttachment>
                var originalDraft = ""
                var originalMode = false
                var originalReview = false
                try {
                    awaitUiFixtureOwner(inst, activity)
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        vmReady = true
                        fixtureVm = vm
                    }
                    waitState(inst, "History hydration required") { vm.chatState.historyLoaded }
                    var compact = false
                    inst.runOnMainSync {
                        originalMessages = vm.chatState.messages.toList()
                        originalAttachments = vm.chatState.pendingAttachments.toList()
                        originalDraft = vm.chatState.composerText
                        originalMode = vm.chatState.isAgentMode
                        originalReview = vm.chatState.requiresComposerModeReview
                        originalStateCaptured = true
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT
                        vm.chatState.chooseComposerMode(false)
                        vm.uiState.activeTab = AgentTab.CHAT
                        vm.chatState.pendingAttachments.clear()
                        vm.chatState.messages.add(ChatMessage(role = ChatRole.USER, content = chatText))
                        vm.chatState.acceptComposerText(draft)
                        assertEquals(ar, vm.uiState.isArabic)
                        assertEquals(language, activity.resources.configuration.locales[0].language)
                        assertEquals(if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR,
                            activity.resources.configuration.layoutDirection)
                        expectedScale?.let { expected ->
                            assertTrue(kotlin.math.abs(activity.resources.configuration.fontScale - expected) < 0.015f)
                        }
                        compact = activity.resources.configuration.screenHeightDp in 1..400
                        expectedCompactIme?.let { assertEquals(it, compact) }
                        check(representativeLocale == null || !compact)
                    }
                    awaitPresent(inst, "initial-chat-history", chatText) { it.text?.toString() == chatText }
                    tapTab(inst, "agent")
                    waitState(inst, "Agent destination must require explicit draft choice") {
                        vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.requiresComposerModeReview &&
                        !vm.chatState.isAgentMode && vm.chatState.composerText == draft
                    }
                    val agentHeader = if (ar) "وكيل SilentExec" else "SilentExec Agent"
                    // The preceding physical navigation and refreshed route proof
                    // distinguish an absent Agent header from an unreached route.
                    awaitPresent(inst, "agent-header", agentHeader) { exact(it, agentHeader) }
                    assertAbsent(inst, "Ordinary chat history displayed in Agent") { it.text?.toString() == chatText }
                    assertIdle(inst, vm, draft)
                    val start = if (ar) "بدء المهمة" else "Start task"
                    val statusTag = "silentexec_agent_execution_status"
                    val interactiveStatus = if (ar) "تفاعلي · على الجهاز · يلزم تفعيل التحكم بالشاشة"
                        else "Interactive · On-device · Screen permission needed"
                    val previewStatus = if (ar) "معاينة فقط · على الجهاز · التحكم بالشاشة متوقف"
                        else "Preview only · On-device · Screen control off"
                    val remoteStatus = if (ar) "تفاعلي · غير محلي · يلزم تفعيل التحكم بالشاشة"
                        else "Interactive · Not on-device · Screen permission needed"
                    fun statusMatches(n: AccessibilityNodeInfo, value: String): Boolean =
                        n.viewIdResourceName == statusTag && exact(n, value) && !n.isClickable
                    fun assertPinnedStatus(phase: String, value: String) {
                        awaitPresent(inst, phase, value) { statusMatches(it, value) }
                    }
                    val spaciousTag = "silentexec_agent_spacious_readiness"
                    fun assertIdleReadiness(previewing: Boolean = false) {
                        val window = checkNotNull(snapshot(inst)) { "Idle viewport evidence unavailable" }
                        val viewport = checkNotNull(select(window,
                            { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false))
                        val area = bounds(viewport)
                        val density = activity.resources.displayMetrics.density
                        val fontScale = activity.resources.configuration.fontScale
                        val spacious = area.height() >= kotlin.math.ceil(440.0 * density).toInt() &&
                            area.width() >= kotlin.math.ceil(320.0 * density).toInt() && fontScale <= 1.15f
                        // In the actual tall matrix (480x960 at font scale 1),
                        // missing the intended spacious composition is a failure,
                        // rather than silently accepting compact fallback.
                        if (expectedCompactIme == false && expectedScale == 1f &&
                            activity.resources.configuration.screenHeightDp >= 800) {
                            assertTrue("Tall Agent body did not exercise spacious readiness", spacious)
                        }
                        if (!spacious) {
                            assertAbsent(inst, "Spacious idle panel shown in compact viewport") {
                                it.viewIdResourceName == spaciousTag
                            }
                            return
                        }
                        val title = if (previewing) {
                            if (ar) "عاين مهمتك" else "Preview your task"
                        } else {
                            if (ar) "يلزم التحكم بالشاشة" else "Screen access needed"
                        }
                        fun titleMatch(n: AccessibilityNodeInfo) =
                            n.viewIdResourceName == spaciousTag && exact(n, title) && !n.isClickable
                        awaitPresent(inst, "spacious-idle-readiness", title, ::titleMatch)
                        val fresh = checkNotNull(snapshot(inst))
                        val body = bounds(checkNotNull(select(fresh,
                            { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)))
                        val heading = bounds(checkNotNull(select(fresh, ::titleMatch, false)))
                        assertTrue("Readiness heading not contained in body", body.contains(heading))
                        assertTrue("Spacious readiness should occupy the central body, not a top strip",
                            heading.centerY() in (body.top + body.height() / 5)..(body.bottom - body.height() / 5))
                        composeRule.waitForIdle()
                        val headings = composeRule.onAllNodesWithTag(spaciousTag, useUnmergedTree = true)
                        assertEquals("Expected exactly one spacious readiness heading", 1, headings.fetchSemanticsNodes().size)
                        val rendered = headings[0]
                        rendered.assertIsDisplayed()
                        assertEquals("Spacious readiness heading clipped",
                            rendered.getUnclippedBoundsInRoot(), rendered.getBoundsInRoot())
                    }
                    fun assertNoSpaciousReadiness(phase: String) {
                        assertAbsent(inst, "Spacious idle panel displayed during $phase") {
                            it.viewIdResourceName == spaciousTag
                        }
                    }
                    assertPinnedStatus("draft-review-mode-source-permission", interactiveStatus)
                    awaitPinnedCompactStart(inst, start, enabled = false)
                    assertNoSpaciousReadiness("draft review")
                    marker(inst, language, dark, "review-preserves-draft")

                    val choose = if (ar) "اختيار الوكيل للمسودة المستعادة" else "Choose Agent for restored draft"
                    clickLabel(inst, choose, scroll = false)
                    waitState(inst, "Explicit agent choice missing") {
                        vm.chatState.isAgentMode && !vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    assertIdle(inst, vm, draft)
                    // Model a restored or delayed mode update that no longer
                    // matches the visible Agent destination. Both send affordances
                    // must fail closed; a reviewed callback may not use a stale route.
                    inst.runOnMainSync {
                        vm.chatState.isAgentMode = false
                        assertTrue(!vm.chatState.requiresComposerModeReview)
                    }
                    awaitTarget(inst, { exact(it, choose) }, actionable = true, scroll = false)
                    awaitPinnedCompactStart(inst, start, enabled = false)
                    assertIdle(inst, vm, draft)
                    clickLabel(inst, choose, scroll = false)
                    waitState(inst, "Explicit repair of mismatch did not preserve draft") {
                        vm.chatState.isAgentMode && vm.chatState.composerText == draft
                    }
                    marker(inst, language, dark, "stale-mode-send-disabled")
                    // The model selector opens the existing engine switcher; opening
                    // or dismissing it must neither load a model nor execute a draft.
                    var modelLabel = ""
                    inst.runOnMainSync { modelLabel = vm.uiState.activeProviderLabel }
                    if (compact) {
                        val initialLabels = listOf(modelLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" },
                            if (ar) "تفاعلي" else "Interactive", if (ar) "العربية" else "English")
                        awaitInitialCompactSelectors(inst, initialLabels)
                    }
                    // The same one pinned Start and read-only safety context must
                    // remain fully visible at every height.
                    assertPinnedStatus("before-start-mode-source-permission", interactiveStatus)
                    awaitPinnedCompactStart(inst, start, enabled = true)
                    inst.runOnMainSync { vm.chatState.acceptComposerText("") }
                    awaitPinnedCompactStart(inst, start, enabled = false)
                    assertIdle(inst, vm, "")
                    assertIdleReadiness()
                    captureRc39UiEvidence(inst, language, dark, compact, "idle") { window ->
                        compactStartNode(window, start, false, minimumTouchPx(inst)) != null &&
                            window.nodes.any { fullyVisible(window, it) && statusMatches(it, interactiveStatus) }
                    }
                    inst.runOnMainSync { vm.chatState.acceptComposerText(draft) }
                    awaitPinnedCompactStart(inst, start, enabled = true)
                    assertIdle(inst, vm, draft)
                    if (compact) marker(inst, language, dark, "compact-pinned-start-geometry")
                    val modelTarget = awaitTarget(inst,
                        { exact(it, modelLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" }) }, true, true)
                    checkTouchTarget(activity, modelTarget)
                    click(inst, modelTarget, sync = false)
                    check(guardedEngineModalBack(inst, activity, vm, draft, modelTarget.window, ar) == "READY_BACK_DISMISSED") {
                        "Guarded engine modal dismissal not proven"
                    }
                    assertIdle(inst, vm, draft)
                    val interactive = if (ar) "تفاعلي" else "Interactive"
                    val preview = if (ar) "معاينة" else "Preview"
                    clickLabel(inst, interactive, scroll = true)
                    clickSettledModeOption(inst, preview, interactive)
                    waitState(inst, "Preview selection did not update actual mode") {
                        vm.uiState.executionMode == com.silentexec.android.core.ExecutionMode.DRY_RUN &&
                        settings.executionMode == com.silentexec.android.core.ExecutionMode.DRY_RUN
                    }
                    assertPinnedStatus("preview-mode-source-permission", previewStatus)
                    assertIdleReadiness(previewing = true)
                    clickLabel(inst, preview, scroll = true)
                    clickSettledModeOption(inst, interactive, preview)
                    waitState(inst, "Interactive selection did not update actual mode") {
                        vm.uiState.executionMode == com.silentexec.android.core.ExecutionMode.INTERACTIVE &&
                        settings.executionMode == com.silentexec.android.core.ExecutionMode.INTERACTIVE
                    }
                    assertPinnedStatus("interactive-restored-mode-source-permission", interactiveStatus)
                    assertIdle(inst, vm, draft)

                    // Synthetic source presentation only; no settings/credential
                    // or provider request is made. Assert not-on-device is truthful.
                    inst.runOnMainSync { vm.uiState.inferenceSource = InferenceSource.OPENAI_COMPAT }
                    try {
                        assertPinnedStatus("nonlocal-mode-source-permission", remoteStatus)
                        assertIdle(inst, vm, draft)
                    } finally {
                        inst.runOnMainSync { vm.uiState.inferenceSource = InferenceSource.OFFLINE }
                    }
                    assertPinnedStatus("local-mode-source-restored", interactiveStatus)

                    // Present a synthetic saved checkpoint in the real workspace,
                    // without persisting, dismissing, resuming, or dispatching it.
                    val recoveryGoal = if (ar) "مهمة اختبار محفوظة" else "Saved task fixture"
                    val recovery = PersistedTaskState(recoveryGoal, AgentWorkingMemory(recoveryGoal),
                        stepHistory = listOf("synthetic step"))
                    inst.runOnMainSync { vm.uiState.resumableTask = recovery }
                    try {
                        awaitTarget(inst, { exact(it, recoveryGoal) }, actionable = false, scroll = true)
                        assertPinnedStatus("saved-task-mode-source-permission", interactiveStatus)
                        assertIdle(inst, vm, draft)
                        assertEquals(null, TaskStateStore.load(ctx))
                        assertNoSpaciousReadiness("recovery")
                        captureRc39UiEvidence(inst, language, dark, compact, "synthetic-recovery") { window ->
                            window.nodes.any { fullyVisible(window, it) && exact(it, recoveryGoal) } &&
                                window.nodes.any { fullyVisible(window, it) && statusMatches(it, interactiveStatus) }
                        }
                    } finally {
                        inst.runOnMainSync { vm.uiState.resumableTask = null }
                    }
                    assertPinnedStatus("recovery-cleared-mode-source-permission", interactiveStatus)
                    marker(inst, language, dark, "real-model-and-mode-controls")
                    // No canned app shortcuts or duplicated Agent/Chat composer route switches.
                    val forbidden = setOf("Open YouTube", "Open Settings", "افتح YouTube", "افتح الإعدادات",
                        "Switch to Chat mode", "Switch to Agent mode", "التبديل إلى وضع المحادثة", "التبديل إلى وضع الوكيل")
                    assertAbsent(inst, "Canned app shortcuts or duplicate mode switches in Agent") {
                        it.text?.toString() in forbidden || it.contentDescription?.toString() in forbidden
                    }
                    val freeform = if (ar) "اقرأ رمز الشاشة المحلية الجديدة" else "Read the current local fixture code"
                    // Exercise a genuine editable control, not a shortcut or direct VM assignment.
                    awaitTarget(inst, { it.isEditable && it.text?.toString() == draft },
                        actionable = false, scroll = false)
                    val current = checkNotNull(snapshot(inst))
                    val editor = checkNotNull(select(current, { it.isEditable && it.text?.toString() == draft }, false))
                    val edit = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, freeform)
                    }
                    assertTrue("Agent free-form editor rejected input",
                        editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, edit))
                    waitState(inst, "Free-form input must update draft without dispatch") { vm.chatState.composerText == freeform }
                    assertIdle(inst, vm, freeform)
                    assertIdleReadiness()
                    captureRc39UiEvidence(inst, language, dark, compact, "freeform-draft") { window ->
                        compactStartNode(window, start, true, minimumTouchPx(inst)) != null &&
                            window.nodes.any { fullyVisible(window, it) && it.isEditable && it.text?.toString() == freeform } &&
                            window.nodes.any { fullyVisible(window, it) && statusMatches(it, interactiveStatus) }
                    }
                    marker(inst, language, dark, "freeform-draft-no-presets")

                    // Generic command, missing model and absent real screen permission.
                    // Start must reach existing admission, then preserve exact draft.
                    inst.runOnMainSync { vm.chatState.acceptComposerText(draft) }
                    val screenDenied = if (ar) "التحكم بالشاشة غير متصل" else "Screen control is not connected"
                    val startControl = awaitPinnedCompactStart(inst, start, enabled = true)
                    checkTouchTarget(activity, startControl)
                    inst.uiAutomation.executeAndWaitForEvent(
                        { click(inst, startControl, sync = false) },
                        { event -> event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString().contains(screenDenied) } }, 6_000
                    ).recycle()
                    assertIdle(inst, vm, draft)
                    marker(inst, language, dark, "start-denied-draft-preserved")

                    val manage = if (ar) "إدارة الصلاحيات" else "Manage permissions"
                    val hub = awaitTarget(inst, { exact(it, manage) }, actionable = true, scroll = true)
                    checkTouchTarget(activity, hub)
                    click(inst, hub)
                    waitState(inst, "Agent permission hub did not open") { vm.uiState.showPermissionsHub }
                    clickSettledPermissionSkip(inst, activity, vm, hub.window, ar)
                    waitState(inst, "Permission hub did not close") { !vm.uiState.showPermissionsHub }
                    assertIdle(inst, vm, draft)
                    assertOffline(inst)
                    marker(inst, language, dark, "permissions-hub-skip")

                    // Physically focus the editable field, check Android's real IME
                    // inset, Send hit target, hidden bottom nav, then dismiss.
                    val editable = awaitTarget(inst, { it.isEditable && it.text?.toString() == draft },
                        actionable = false, scroll = false)
                    click(inst, editable, sync = false)
                    // Same pinned Start is used with the keyboard open.
                    val imeDeadline = SystemClock.uptimeMillis() + 12_000
                    var imeVerified = false
                    while (SystemClock.uptimeMillis() < imeDeadline) {
                        val top = keyboardTop(inst, activity)
                        // A complete snapshot of the active app is mandatory;
                        // do not mistake an inaccessible/foreign keyboard window for hidden navigation.
                        val window = snapshot(inst)
                        val field = window?.let { select(it, { n -> n.isEditable && n.text?.toString() == draft }, false) }
                        val control = window?.let {
                            compactStartNode(it, start, true, minimumTouchPx(inst))
                        }
                        val status = window?.let { select(it, { n -> statusMatches(n, interactiveStatus) }, false) }
                        val navVisible = window?.nodes?.any {
                            it.isVisibleToUser && !bounds(it).isEmpty && it.viewIdResourceName == "silentexec_nav_agent"
                        }
                        if (top != null && window != null && field != null && control != null &&
                            status != null && navVisible == false) {
                            val fieldBounds = bounds(field)
                            val target = bounds(control)
                            val statusArea = bounds(status)
                            val min = 48 * activity.resources.displayMetrics.density
                            if (!fieldBounds.isEmpty && fieldBounds.bottom <= top + 2 &&
                                !target.isEmpty && target.bottom <= top &&
                                fullyVisible(window, status) && statusArea.bottom <= top &&
                                statusArea.bottom <= target.top && !Rect.intersects(statusArea, fieldBounds) &&
                                target.width() + 2 >= min && target.height() + 2 >= min) {
                                imeVerified = true
                                break
                            }
                        }
                        SystemClock.sleep(100)
                    }
                    assertTrue("Pinned Agent Start and read-only safety context must remain fully above the visible keyboard", imeVerified)
                    expectedCompactIme?.let { expected ->
                        inst.runOnMainSync {
                            val actual = activity.resources.configuration.screenHeightDp in 1..400
                            assertEquals("Test did not exercise requested compact IME branch", expected, actual)
                        }
                    }
                    assertNoSpaciousReadiness("IME")
                    captureRc39UiEvidence(inst, language, dark, compact, "ime") { window ->
                        val top = keyboardTop(inst, activity)
                        val control = compactStartNode(window, start, true, minimumTouchPx(inst))
                        val status = select(window, { statusMatches(it, interactiveStatus) }, false)
                        val field = select(window, { it.isEditable && it.text?.toString() == draft }, false)
                        top != null && control != null && status != null && field != null &&
                            fullyVisible(window, status) && bounds(status).bottom <= top &&
                            bounds(status).bottom <= bounds(control).top && bounds(control).bottom <= top &&
                            bounds(field).bottom <= top + 2 && !Rect.intersects(bounds(status), bounds(field)) &&
                            window.nodes.none {
                                it.isVisibleToUser && !bounds(it).isEmpty &&
                                    it.viewIdResourceName == "silentexec_nav_agent"
                            }
                    }
                    assertTrue(inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                    val hideDeadline = SystemClock.uptimeMillis() + 8_000
                    while (keyboardTop(inst, activity) != null && SystemClock.uptimeMillis() < hideDeadline) SystemClock.sleep(100)
                    assertEquals(null, keyboardTop(inst, activity))
                    assertIdle(inst, vm, draft)
                    marker(inst, language, dark, "ime-send-and-draft")

                    // Install an inert engine exactly as in the existing approval
                    // fixture. Any inference/action call fails the test loudly.
                    val engine = com.silentexec.android.exec.AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN },
                        observer = com.silentexec.android.exec.ScreenObserver {
                            com.silentexec.android.exec.ScreenObservation("isolated.fixture", emptyList())
                        },
                        customDecider = { error("Workspace fixture must never infer") },
                        verifiedPerformer = { _, _ -> error("Workspace fixture must never dispatch") }
                    )
                    inst.runOnMainSync {
                        vm.uiState.traceItems.add(com.silentexec.android.ui.TraceItem.UserGoal(text = fixtureGoal))
                        vm.activeEngine = engine
                        vm.uiState.runningSessionId = vm.chatState.activeSessionId
                        vm.uiState.isRunning = true
                    }
                    awaitPresent(inst, "current-live-mission", fixtureGoal) { exact(it, fixtureGoal) }
                    assertPinnedStatus("running-mode-source-permission", interactiveStatus)
                    assertAbsent(inst, "Actionable idle configuration controls displayed during active mission") {
                        it.isClickable && (exact(it, modelLabel) || exact(it, interactive) ||
                            exact(it, preview) || exact(it, start) ||
                            exact(it, if (ar) "إعدادات المهمة" else "Task controls"))
                    }
                    assertNoSpaciousReadiness("running task")
                    val stopLabel = if (ar) "إيقاف مهمة الوكيل" else "Stop agent task"
                    captureRc39UiEvidence(inst, language, dark, compact, "synthetic-running-stop",
                        criticalGeometry = { window ->
                            runningEvidenceGeometry(window, stopLabel, fixtureGoal, minimumTouchPx(inst)) {
                                statusMatches(it, interactiveStatus)
                            }
                        }) { window ->
                        window.nodes.any { fullyVisible(window, it) && exact(it, fixtureGoal) } &&
                            window.nodes.any { fullyVisible(window, it) && statusMatches(it, interactiveStatus) }
                    }
                    tapTab(inst, "chat")
                    waitState(inst, "Chat destination lost current Agent run") {
                        vm.uiState.activeTab == AgentTab.CHAT && vm.activeEngine === engine && vm.uiState.isRunning &&
                        vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    awaitPresent(inst, "return-chat-history", chatText) { it.text?.toString() == chatText }
                    assertAbsent(inst, "Mission displayed in Chat surface") { it.text?.toString() == fixtureGoal }
                    val stop = if (ar) "إيقاف مهمة الوكيل" else "Stop agent task"
                    val stopTarget = awaitTarget(inst, { exact(it, stop) }, actionable = true, scroll = false)
                    click(inst, stopTarget.copy(minTouchPx = minimumTouchPx(inst)))
                    waitState(inst, "Global Stop must retire exact engine from Chat") {
                        vm.activeEngine == null && !vm.uiState.isRunning && vm.uiState.runningSessionId == null
                    }
                    assertEquals(null, TaskStateStore.load(ctx))
                    marker(inst, language, dark, "global-stop-from-chat")

                    val chooseChat = if (ar) "اختيار المحادثة للمسودة المستعادة" else "Choose Chat for restored draft"
                    clickLabel(inst, chooseChat, scroll = false)
                    waitState(inst, "Explicit Chat choice must preserve task text for editing only") {
                        !vm.chatState.isAgentMode && !vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    // A synthetic attachment also must survive navigation without
                    // automatic reclassification or an implicit send.
                    val attachment = ChatAttachment(kind = AttachmentKind.DOCUMENT,
                        displayName = "workspace-fixture.txt", mimeType = "text/plain",
                        sizeBytes = 8, extractedText = "fixture")
                    inst.runOnMainSync {
                        vm.chatState.acceptComposerText("")
                        vm.chatState.pendingAttachments.add(attachment)
                    }
                    tapTab(inst, "agent")
                    waitState(inst, "Attachment-bearing draft requires review") {
                        vm.chatState.requiresComposerModeReview &&
                        vm.chatState.pendingAttachments.singleOrNull() == attachment
                    }
                    inst.runOnMainSync {
                        assertTrue(!vm.uiState.isRunning && vm.activeEngine == null && !vm.chatState.isStreaming)
                    }
                    marker(inst, language, dark, "attachment-preserved")
                } finally {
                    activity.cancelAgentLoop()
                    inst.runOnMainSync {
                        if (vmReady && originalStateCaptured) {
                            vm.chatState.messages.clear()
                            vm.chatState.messages.addAll(originalMessages)
                            vm.chatState.pendingAttachments.clear()
                            vm.chatState.pendingAttachments.addAll(originalAttachments)
                            vm.chatState.acceptComposerText(originalDraft)
                            vm.chatState.chooseComposerMode(originalMode)
                            if (originalReview) vm.chatState.requireComposerModeReview()
                            vm.uiState.traceItems.clear()
                        }
                        activity.finish()
                    }
                    inst.waitForIdleSync()
                    fixtureActivity = null
                    fixtureVm = null
                    assertOffline(inst)
                }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.executionMode = oldMode
            settings.onboardingReadinessShown = oldOnboarding
        }
    }

    private data class ModalSample(
        val rootId: Int, val rootArea: Rect?, val complete: Boolean,
        val ownApps: Int, val activeApps: Int, val focusedApps: Int,
        val infrastructure: Int, val ime: Boolean, val foreign: Boolean,
        val header: Int, val headerArea: AgentCapturedBounds?, val agentHeader: Int, val flag: Boolean,
        val inventory: List<String>
    )

    // Exact readiness guard already exercised on Arabic compact API34.
    private fun guardedEngineModalBack(
        inst: Instrumentation, activity: MainActivity, vm: SilentExecSessionViewModel,
        draft: String, pageId: Int, ar: Boolean
    ): String {
        val ui = inst.uiAutomation
        val ctx = inst.targetContext
        val header = if (ar) "تبديل محرك الذكاء الاصطناعي" else "Switch AI Engine"
        val agentHeader = if (ar) "وكيل SilentExec" else "SilentExec Agent"
        fun report(kind: String, value: String) {
            assertOffline(inst)
            inst.sendStatus(2, Bundle().apply { putString(kind, value) })
        }
        fun result(value: String): String {
            report("agent_modal_result", value)
            return value
        }
        // Inventory contains only numeric window identity, enum type and ownership flags;
        // never emit titles, labels, screen contents, or arbitrary package names.
        fun observe(): ModalSample {
            assertIdle(inst, vm, draft)
            assertOffline(inst)
            var flag = false
            inst.runOnMainSync {
                check(vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode)
                check(!vm.uiState.showPermissionsHub)
                flag = vm.uiState.showEngineSwitcherSheet
            }
            fun inventory(): List<String>? {
                val windows = ui.windows
                if (windows.isEmpty() || windows.size > 16 || windows.map { it.id }.distinct().size != windows.size) return null
                return windows.map { window ->
                    val pkg = window.root?.packageName?.toString()
                    val own = pkg == ctx.packageName
                    val infrastructure = window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                        !window.isActive && !window.isFocused && pkg in setOf("android", "com.android.systemui")
                    val role = when {
                        own && window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
                        infrastructure -> "INFRA"
                        window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                        else -> "OTHER"
                    }
                    "${window.id},${window.type},${if (window.isActive) 1 else 0},${if (window.isFocused) 1 else 0},$role"
                }.sorted()
            }
            val before = inventory()
            val root = snapshot(inst)
            val after = inventory()
            val complete = before != null && before == after && root != null
            val inventory = if (complete) checkNotNull(after) else emptyList()
            val entries = inventory.map { it.split(",") }
            val own = entries.filter { it[4] == "APP" }
            val active = own.filter { it[2] == "1" }
            val focused = own.filter { it[3] == "1" }
            val sameActive = root != null && active.singleOrNull()?.get(0) == root.id.toString()
            val sameFocus = root != null && focused.singleOrNull()?.get(0) == root.id.toString()
            val valid = complete && sameActive && sameFocus
            fun matches(label: String): List<AgentCapturedNode>? = if (!valid || root == null) null else root.captured.filter {
                it.visible && root.area.agentCapturedBounds().contains(it.area) &&
                    (it.text == label || it.description == label)
            }
            val modalHeaders = matches(header)
            return ModalSample(root?.id ?: -1, root?.area, valid, own.size, active.size, focused.size,
                entries.count { it[4] == "INFRA" }, entries.any { it[4] == "IME" } || keyboardTop(inst, activity) != null,
                !complete || entries.any { it[4] == "OTHER" }, modalHeaders?.size ?: -1,
                modalHeaders?.singleOrNull()?.area, matches(agentHeader)?.size ?: -1, flag, inventory)
        }
        fun row(phase: String, elapsed: Long, sample: ModalSample) {
            report("agent_modal_sample", "$phase,$elapsed,${sample.rootId},${if (sample.complete) 1 else 0}," +
                "${sample.ownApps},${sample.activeApps},${sample.focusedApps},${sample.infrastructure}," +
                "${if (sample.ime) 1 else 0},${if (sample.foreign) 1 else 0},${sample.header},${sample.agentHeader},${if (sample.flag) 1 else 0}," +
                (sample.headerArea?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE") + "," +
                sample.inventory.joinToString(";").ifBlank { "NONE" })
        }
        fun ready(s: ModalSample): Boolean =
            s.complete && !s.ime && !s.foreign && s.flag && s.header == 1 && s.headerArea != null && s.agentHeader == 0 &&
                s.rootId != pageId && s.rootArea?.isEmpty == false && s.ownApps in 1..2 &&
                s.inventory.filter { it.endsWith(",APP") }.all { it.substringBefore(",").toInt() in setOf(pageId, s.rootId) }
        val opened = SystemClock.uptimeMillis()
        var previous: ModalSample? = null
        var stable: ModalSample? = null
        for (index in 0 until 12) {
            if (index > 0 && SystemClock.uptimeMillis() - opened >= 3_000) break
            val sample = observe()
            row("OPEN", SystemClock.uptimeMillis() - opened, sample)
            if (ready(sample) && sample == previous) {
                stable = sample
                break
            }
            previous = sample
            SystemClock.sleep(120)
        }
        if (stable == null) {
            return result("MOUNT_NOT_PROVEN")
        }
        assertOffline(inst)
        val fresh = observe()
        val preBackElapsed = SystemClock.uptimeMillis() - opened
        if (!ready(fresh) || fresh != stable) {
            row("PRE_BACK", preBackElapsed, fresh)
            return result("MOUNT_CHANGED")
        }
        // No instrumentation/logging IPC between the final complete
        // observation and the single guarded Back action.
        val back = ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        val sent = SystemClock.uptimeMillis()
        row("PRE_BACK", preBackElapsed, fresh)
        if (!back) {
            return result("BACK_NOT_ACKNOWLEDGED")
        }
        var previousClosed: ModalSample? = null
        var closed = false
        for (index in 0 until 30) {
            if (index > 0 && SystemClock.uptimeMillis() - sent >= 6_000) break
            val sample = observe()
            row("POST_BACK", SystemClock.uptimeMillis() - sent, sample)
            val restored = sample.complete && !sample.ime && !sample.foreign && !sample.flag &&
                sample.rootId == pageId && sample.ownApps == 1 && sample.header == 0 && sample.agentHeader == 1
            if (restored && sample == previousClosed) {
                closed = true
                break
            }
            previousClosed = sample
            SystemClock.sleep(120)
        }
        return result(if (closed) "READY_BACK_DISMISSED" else "BACK_DISMISS_NOT_PROVEN")
    }

    private fun assertIdle(inst: Instrumentation, vm: SilentExecSessionViewModel, draft: String) {
        inst.runOnMainSync {
            assertEquals(draft, vm.chatState.composerText)
            assertTrue(!vm.uiState.isRunning && !vm.chatState.isStreaming && !vm.chatState.isModelLoading)
            assertTrue(vm.activeEngine == null && vm.activeAgentJob == null && !vm.agentModelWork.hasOutstandingWork())
            assertTrue(vm.uiState.traceItems.isEmpty())
        }
        assertEquals(null, TaskStateStore.load(inst.targetContext))
    }

    private fun waitState(inst: Instrumentation, message: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < until) {
            var ok = false
            inst.runOnMainSync { ok = condition() }
            if (ok) return
            SystemClock.sleep(100)
        }
        error(message)
    }

    private fun assertOffline(inst: Instrumentation) {
        val ctx = inst.targetContext
        val connectivity = checkNotNull(ctx.getSystemService(android.net.ConnectivityManager::class.java))
        assertEquals("Agent fixture must have NO active network", null, connectivity.activeNetwork)
        assertTrue("RECORD_AUDIO must remain denied",
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        assertEquals("Agent fixture must not bind real Accessibility service", null,
            com.silentexec.android.exec.SilentExecAccessibilityService.get())
    }

    private fun ownsActivity(inst: Instrumentation): Boolean {
        val activity = fixtureActivity ?: return false
        val vm = fixtureVm ?: return false
        var own = false
        inst.runOnMainSync {
            own = !activity.isDestroyed && !activity.isFinishing &&
                MainActivity.activeInstance === activity && vm.hasRuntimeAdmission() &&
                androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).contains(activity)
        }
        return own
    }

    /**
     * Reject foreign, inactive, incomplete, or changing windows. A capped scan
     * is evidence only when completed; an overflow is a failure, never absence.
     */
    private fun snapshot(inst: Instrumentation, movementPin: AgentViewportPin? = null): ActiveWindow? {
        var previous = captureWindow(inst, movementPin) ?: return null
        // Compare complete independent descriptors only for scroll signatures,
        // where mixed descendant samples could masquerade as movement. Other
        // callers already revalidate their exact live targets and geometry,
        // and do not need unrelated animated nodes to be identical.
        if (movementPin == null) return previous
        // A changing but still owned tree may settle during bounded read-only
        // observation; a missing, foreign, or different window fails closed.
        repeat(3) {
            val current = captureWindow(inst, movementPin) ?: return null
            if (current.id != previous.id || current.area != previous.area ||
                current.packageName != previous.packageName) {
                check(movementPin == null) { "Pinned window identity changed across captures" }
                return null
            }
            if (matchingAgentCaptures(previous.captured, current.captured)) return current
            previous = current
            SystemClock.sleep(50)
        }
        return null
    }

    private fun captureWindow(
        inst: Instrumentation,
        movementPin: AgentViewportPin? = null,
        refreshOwnedNodes: Boolean = true
    ): ActiveWindow? {
        // Cached trees exist only for explicit diagnostics, never for an
        // acceptance snapshot, pinned observation or a pre-dispatch check.
        check(refreshOwnedNodes || movementPin == null) { "Pinned Agent observation cannot use cached nodes" }
        // During the bounded post-scroll observation, identity failures must
        // throw, whereas a transient incomplete/changing descendant tree can
        // return no evidence. Never dispatch or repin while waiting.
        fun identity(valid: Boolean): Boolean {
            check(valid || movementPin == null) { "Pinned Agent application window identity lost during capture" }
            return valid
        }
        // The empty Compose test rule installs a controlled frame clock.
        // Wall-clock sleeps alone do not advance pending composition. Before
        // each external observation, let the rule settle pending frames and
        // Android layout/draw work on its supported, auto-advancing clock.
        // We are on the same off-main instrumentation path as runOnMainSync;
        // waiting on main would deadlock. Afterwards re-observe and retain
        // every ownership, identity, complete-tree and geometry check.
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            "Compose fixture synchronization must run off main"
        }
        check(composeRule.mainClock.autoAdvance) { "Compose fixture clock must auto-advance" }
        composeRule.waitForIdle()
        if (!identity(ownsActivity(inst))) return null
        val pkg = inst.targetContext.packageName
        val ui = inst.uiAutomation
        val root = ui.rootInActiveWindow
        if (!identity(root != null)) return null
        val ownedRoot = checkNotNull(root)
        val id = ownedRoot.windowId
        if (!identity(ownedRoot.packageName?.toString() == pkg)) return null
        // Anchor outer geometry from the refreshed root itself; the cached
        // root may report a pre-IME or pre-layout rectangle. Window identity
        // must remain exact, and a pre-existing pin may never be moved here.
        if (refreshOwnedNodes && !identity(ownedRoot.refresh() && ownedRoot.windowId == id &&
                ownedRoot.packageName?.toString() == pkg)) return null
        val area = bounds(ownedRoot)
        fun currentIdentity(candidate: AccessibilityNodeInfo?, refreshCandidate: Boolean = refreshOwnedNodes): Boolean {
            if (candidate == null || candidate.windowId != id || candidate.packageName?.toString() != pkg) return false
            if (refreshCandidate && !candidate.refresh()) return false
            return candidate.windowId == id && candidate.packageName?.toString() == pkg &&
                bounds(candidate) == area && !area.isEmpty &&
                (movementPin == null || (id == movementPin.windowId && area == movementPin.windowArea)) &&
                ui.windows.singleOrNull {
                    it.id == id && it.isActive &&
                        it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                }?.root?.packageName?.toString() == pkg && ownsActivity(inst)
        }
        if (!identity(currentIdentity(ownedRoot, refreshCandidate = false))) return null
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val captured = mutableListOf<AgentCapturedNode>()
        queue.add(ownedRoot to -1)
        while (queue.isNotEmpty()) {
            if (nodes.size >= 512) error("Active application tree exceeded complete 512-node fixture budget")
            val (node, parentIndex) = queue.removeFirst()
            if (!identity(node.windowId == id && node.packageName?.toString() == pkg)) return null
            if (refreshOwnedNodes && parentIndex >= 0) {
                // The root was refreshed before anchoring outer geometry.
                // A complete cached tree can report obsolete bounds, labels,
                // enabled state or action availability after real Compose
                // changes. Refresh each owned live node before capturing its
                // descriptor. Pinned movement still requires the unchanged
                // double-capture proof and exact pin; no partial trees.
                val before = bounds(node)
                val beforeChildren = node.childCount
                if (!node.refresh()) {
                    identity(currentIdentity(ui.rootInActiveWindow))
                    return null
                }
                if (!identity(node.windowId == id && node.packageName?.toString() == pkg)) return null
                if (before != bounds(node) || beforeChildren != node.childCount) {
                    // Synthetic fixture geometry metadata only; no node text.
                    android.util.Log.i("AgentScrollQA", "fresh_descriptor_changed")
                }
            }
            val index = nodes.size
            val childCount = node.childCount
            nodes.add(node)
            check(childCount <= 512 - nodes.size - queue.size) { "Active application tree exceeded complete 512-node fixture budget" }
            captured.add(AgentCapturedNode(
                parentIndex, childCount, id, pkg, node.viewIdResourceName, node.text?.toString(),
                node.contentDescription?.toString(), node.isVisibleToUser, bounds(node).agentCapturedBounds()
            ))
            for (child in 0 until childCount) {
                // Every provider child is queried exactly once. A null child
                // invalidates the entire root snapshot, never a partial result.
                val next = node.getChild(child)
                if (next == null) {
                    // No partial descriptor escapes. Check the pinned identity
                    // again before permitting the observation loop to wait.
                    if (movementPin != null) identity(currentIdentity(ui.rootInActiveWindow))
                    return null
                }
                queue.add(next to index)
            }
        }
        if (!identity(currentIdentity(ui.rootInActiveWindow))) return null
        if (!identity(captured.first().area == area.agentCapturedBounds())) return null
        return ActiveWindow(id, area, pkg, nodes.toList(), captured.toList())
    }

    private fun exact(node: AccessibilityNodeInfo, label: String): Boolean =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun fullyVisible(window: ActiveWindow, node: AccessibilityNodeInfo): Boolean {
        val r = bounds(node)
        return node.isVisibleToUser && !r.isEmpty && window.area.contains(r)
    }

    private fun select(window: ActiveWindow, match: (AccessibilityNodeInfo) -> Boolean, actionable: Boolean): AccessibilityNodeInfo? {
        check(window.nodes.size == window.captured.size)
        // Resolve the action-bearing ancestor using the complete capture's
        // immutable membership, never a fresh getParent() call into the
        // Accessibility cache (which can return an older handle). Keep the
        // existing 32-member cap and exact live action/visibility checks.
        fun actionableAncestor(index: Int): AccessibilityNodeInfo? {
            var current = index
            repeat(32) {
                val node = window.nodes[current]
                if (node.windowId == window.id && fullyVisible(window, node) && node.isClickable &&
                    node.isEnabled && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) return node
                val parent = window.captured[current].parentIndex
                if (parent == -1) return null
                check(parent in 0 until current) { "Invalid captured Agent ancestor membership" }
                current = parent
            }
            return null
        }
        val candidates = window.nodes.indices.filter {
            val node = window.nodes[it]
            fullyVisible(window, node) && match(node)
        }.mapNotNull { index ->
            if (!actionable) window.nodes[index] else actionableAncestor(index)
        }.distinctBy { listOf(it.windowId, bounds(it), it.viewIdResourceName, it.className?.toString()) }
        check(candidates.size <= 1) { "Ambiguous exact control in active application window: ${candidates.size}" }
        return candidates.singleOrNull()
    }

    private fun awaitPresent(
        inst: Instrumentation,
        phase: String,
        exactText: String,
        match: (AccessibilityNodeInfo) -> Boolean
    ) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        var cachedComplete = 0
        var cachedVisible = 0
        var freshComplete = 0
        var freshMatch = 0
        var attempts = 0
        fun report(result: String) {
            inst.sendStatus(2, Bundle().apply {
                putString("agent_presence_observation",
                    "$phase,$result,attempts=$attempts,cached_complete=$cachedComplete," +
                        "cached_visible=$cachedVisible,fresh_complete=$freshComplete,fresh_match=$freshMatch")
            })
        }
        while (SystemClock.uptimeMillis() < deadline) {
            attempts++
            // Observe the cache once for diagnosis only. A cached positive
            // never satisfies a real external presence assertion.
            if (attempts == 1) {
                val cached = captureWindow(inst, refreshOwnedNodes = false)
                if (cached != null) {
                    cachedComplete++
                    if (cached.nodes.any { fullyVisible(cached, it) && match(it) }) cachedVisible++
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            val fresh = snapshot(inst)
            if (fresh != null) {
                freshComplete++
                freshMatch += fresh.nodes.count(match)
                if (fresh.nodes.any { fullyVisible(fresh, it) && match(it) }) {
                    report("refreshed-visible")
                    return
                }
            }
            SystemClock.sleep(100)
        }
        // Diagnostic only: distinguish a Compose view that actually displays
        // the expected synthetic text from incomplete/stale external evidence.
        // This never satisfies the pre-existing external visibility assertion.
        val rendered = runCatching {
            check(ownsActivity(inst))
            val matches = composeRule.onAllNodes(hasText(exactText, substring = false), useUnmergedTree = true)
            val count = matches.fetchSemanticsNodes().size
            if (count != 1) "compose_count=$count" else {
                val node = matches[0]
                node.assertIsDisplayed()
                val visible = node.getBoundsInRoot()
                val full = node.getUnclippedBoundsInRoot()
                check(ownsActivity(inst))
                "compose_count=1,displayed=true,unclipped=${visible == full}," +
                    "positive_geometry=${visible.right > visible.left && visible.bottom > visible.top}"
            }
        }.getOrDefault("compose_visibility_unproven")
        report("failed,$rendered")
        error("Expected content not visible in complete owned active window ($phase; $rendered)")
    }

    private fun assertAbsent(inst: Instrumentation, message: String, match: (AccessibilityNodeInfo) -> Boolean) {
        val window = checkNotNull(snapshot(inst)) { "Cannot prove absence without complete active owned window" }
        assertTrue(message, window.nodes.none {
            it.isVisibleToUser && !bounds(it).isEmpty && Rect.intersects(window.area, bounds(it)) && match(it)
        })
    }

    private fun signature(window: ActiveWindow, viewport: AccessibilityNodeInfo, pin: Rect): List<String> {
        // select(..., actionable=false) yields the direct handle from this
        // snapshot. Use it solely to find its immutable captured membership.
        // No bounds, text, parent or child provider query in the signature.
        val index = window.nodes.indexOfFirst { it === viewport }
        check(window.nodes.size == window.captured.size) { "Incomplete Agent snapshot descriptor" }
        return immutableAgentScrollSignature(
            window.captured, window.id, window.packageName, window.area.agentCapturedBounds(),
            index, pin.agentCapturedBounds()
        )
    }

    private fun ownsAgentViewport(
        inst: Instrumentation,
        expectedActivity: MainActivity,
        expectedVm: SilentExecSessionViewModel
    ): Boolean {
        if (fixtureActivity !== expectedActivity || fixtureVm !== expectedVm || !ownsActivity(inst)) return false
        var agentVisible = false
        inst.runOnMainSync {
            agentVisible = expectedVm.uiState.activeTab == AgentTab.AGENT &&
                !expectedVm.uiState.showPermissionsHub && !expectedVm.uiState.showEngineSwitcherSheet
        }
        return agentVisible && fixtureActivity === expectedActivity && fixtureVm === expectedVm
    }

    /**
     * A mode dropdown can still own the active application window while its
     * dismissal transitions back to the Agent page. Do not pin that transient
     * window. No interaction is permitted while acquiring the first viewport:
     * both positive samples must be from the same owned Agent page, active
     * window and exact viewport geometry. The original search deadline is used.
     */
    private fun awaitAgentViewportPin(
        inst: Instrumentation,
        deadline: Long,
        expectedActivity: MainActivity,
        expectedVm: SilentExecSessionViewModel,
        frozenWindow: AgentViewportPin? = null
    ): AgentViewportPin {
        // The first positive owned viewport fixes the application window ID
        // and outer area for this acquisition, even if the inner viewport
        // settles to different bounds before any semantic scroll.
        var anchor = frozenWindow
        var previous: AgentViewportPin? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val fixed = anchor
            if (fixed != null) {
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) {
                    "Agent owner or route changed during pre-dispatch viewport stabilization"
                }
            }
            val window = if (fixed == null) captureWindow(inst, refreshOwnedNodes = true)
                else snapshot(inst, movementPin = fixed)
            val viewport = if (window != null && ownsAgentViewport(inst, expectedActivity, expectedVm)) {
                select(window, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
            } else null
            val current = if (window != null && viewport != null) {
                AgentViewportPin(window.id, Rect(window.area), bounds(viewport))
            } else null
            if (current != null) {
                if (fixed == null) anchor = current
                else check(current.windowId == fixed.windowId && current.windowArea == fixed.windowArea) {
                    "Agent window changed during pre-dispatch viewport stabilization"
                }
                // Both samples are fresh, complete and owned; the second
                // additionally uses the coherent duplicate-descriptor proof.
                if (current == previous) return current
            }
            previous = current
            SystemClock.sleep(120)
        }
        error("No stable complete owned Agent workspace viewport before semantic scroll")
    }

    private fun awaitTarget(
        inst: Instrumentation,
        match: (AccessibilityNodeInfo) -> Boolean,
        actionable: Boolean,
        scroll: Boolean
    ): Target {
        val deadline = SystemClock.uptimeMillis() + 15_000
        val minTouchPx = if (scroll && actionable) {
            minimumTouchPx(inst)
        } else 0
        fun fullTouch(rect: Rect): Boolean = rect.width() >= minTouchPx && rect.height() >= minTouchPx
        fun stable(window: ActiveWindow, node: AccessibilityNodeInfo, viewport: Rect? = null): Target? {
            val r = bounds(node)
            if (!fullTouch(r) || (viewport != null && !viewport.contains(r))) return null
            SystemClock.sleep(120)
            val movementPin = viewport?.let { AgentViewportPin(window.id, Rect(window.area), Rect(it)) }
            val latest = snapshot(inst, movementPin = movementPin) ?: return null
            if (latest.id != window.id) return null
            val next = select(latest, match, actionable) ?: return null
            if (viewport != null) {
                val freshViewport = select(latest, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: return null
                if (bounds(freshViewport) != viewport || !viewport.contains(bounds(next))) return null
            }
            return if (bounds(next) == r && fullTouch(bounds(next))) {
                Target(window.id, r, match, actionable, viewport, minTouchPx,
                    pinnedWindowArea = movementPin?.windowArea)
            } else null
        }
        if (!scroll) {
            while (SystemClock.uptimeMillis() < deadline) {
                val window = snapshot(inst)
                if (window != null) select(window, match, actionable)?.let { stable(window, it)?.let { out -> return out } }
                SystemClock.sleep(100)
            }
            error("Exact unique control not visible in complete active owned window")
        }

        // The production Agent LazyColumn is the ONLY permitted scroll surface.
        // Never physically swipe a broad area containing task controls.
        val expectedActivity = checkNotNull(fixtureActivity) { "Agent owner missing before scroll" }
        val expectedVm = checkNotNull(fixtureVm) { "Agent session missing before scroll" }
        var pin = awaitAgentViewportPin(inst, deadline, expectedActivity, expectedVm)
        val expectedWindow = pin.windowId
        val expectedArea = Rect(pin.windowArea)
        var scrollDispatched = false
        var preDispatchReacquisitions = 0
        fun reacquireBeforeDispatch(reason: String) {
            check(!scrollDispatched) { "Refusing viewport reacquisition after semantic scroll dispatch" }
            check(preDispatchReacquisitions < 2 && SystemClock.uptimeMillis() < deadline) {
                "Bounded pre-dispatch Agent viewport reacquisition exhausted"
            }
            preDispatchReacquisitions++
            check(ownsAgentViewport(inst, expectedActivity, expectedVm))
            pin = awaitAgentViewportPin(inst, deadline, expectedActivity, expectedVm, frozenWindow = pin)
            check(pin.windowId == expectedWindow && pin.windowArea == expectedArea)
            inst.sendStatus(2, Bundle().apply {
                putString("agent_pre_dispatch_viewport",
                    "$reason,reacquisition=$preDispatchReacquisitions")
            })
        }
        for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            for (attempt in 0 until 8) {
                check(SystemClock.uptimeMillis() < deadline) { "Bounded Agent semantic scroll deadline" }
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent workspace owner or destination changed after pin" }
                // The target and the scroll action must be evaluated from the
                // same fresh coherent pinned capture. A cached target result
                // can miss a just-revealed suggestion and scroll past it.
                val actionWindow = checkNotNull(snapshot(inst, movementPin = pin)) {
                    "No coherent pinned window before semantic scroll"
                }
                check(actionWindow.id == expectedWindow && actionWindow.area == pin.windowArea) { "Agent window changed before semantic scroll" }
                val actionViewport = select(actionWindow, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: error("Missing unique pinned viewport before semantic scroll")
                val vp = bounds(actionViewport)
                if (vp != pin.viewport) {
                    // No action has been tried yet: stabilize fresh geometry
                    // in the SAME owned window, with the original deadline.
                    // Once any scroll is attempted the pin remains immutable.
                    reacquireBeforeDispatch("viewport_geometry_changed")
                    continue
                }
                val matched = select(actionWindow, match, actionable)
                val scrollable = actionViewport.isScrollable
                when (pinnedAgentTargetDecision(vp.agentCapturedBounds(),
                    matched?.let { bounds(it).agentCapturedBounds() }, minTouchPx, scrollable)) {
                    AgentPinnedTargetDecision.CONFIRM_VISIBLE -> {
                        // No further dispatch when the real target is already in
                        // the full touch area. Require the independent fresh read.
                        val confirmed = stable(actionWindow, checkNotNull(matched), vp)
                        if (confirmed == null) {
                            reacquireBeforeDispatch("target_geometry_unstable")
                            continue
                        }
                        if (!scrollable) {
                            // A tall dashboard can fit all children. No scroll is
                            // needed for a fully visible, freshly confirmed target.
                            // Do not emit node content or weaken physical tap checks.
                            inst.sendStatus(2, Bundle().apply {
                                putString("agent_pinned_target", "visible_without_scrollability")
                            })
                        }
                        return confirmed
                    }
                    AgentPinnedTargetDecision.SCROLL -> Unit
                    AgentPinnedTargetDecision.BLOCKED ->
                        error("No fully visible Agent target in the non-scrollable pinned viewport")
                }
                // A fresh complete provider read, not a cached advertised
                // action, determines whether this direction is available.
                if (actionViewport.actionList.none { it.id == action }) break
                val before = signature(actionWindow, actionViewport, pin.viewport)
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent owner changed immediately before semantic scroll" }
                val activeNow = checkNotNull(inst.uiAutomation.rootInActiveWindow) { "Active window lost immediately before semantic scroll" }
                check(activeNow.windowId == expectedWindow && activeNow.packageName?.toString() == inst.targetContext.packageName) {
                    "Agent active window changed immediately before semantic scroll"
                }
                // Record the attempt before dispatch. A false result is
                // not proof the action had no side effect; never repin/retry
                // that uncertain action.
                scrollDispatched = true
                check(actionViewport.performAction(action)) { "Advertised Agent semantic scroll did not execute" }
                // Measured compact RTL scroll needed 12 coherent observations;
                // allow a bounded settling margin without another dispatch.
                val movementDeadline = minOf(deadline, SystemClock.uptimeMillis() + 3_000)
                var changed = false
                while (SystemClock.uptimeMillis() < movementDeadline) {
                    check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent workspace owner or destination changed during scroll" }
                    val latest = snapshot(inst, movementPin = pin)
                    if (latest == null) {
                        // A valid pinned window has no coherent descendant proof yet.
                        // Await only within the original deadline; no scroll retry.
                        SystemClock.sleep(100)
                        continue
                    }
                    check(latest.id == expectedWindow && latest.area == pin.windowArea) { "Agent scroll retargeted a different window" }
                    val freshViewport = select(latest, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                        ?: error("Agent scroll surface disappeared")
                    check(bounds(freshViewport) == vp) { "Agent scroll viewport moved" }
                    if (signature(latest, freshViewport, pin.viewport) != before) {
                        changed = true
                        break
                    }
                    SystemClock.sleep(100)
                }
                check(changed) { "Semantic scroll produced no observable progress" }
            }
        }
        error("Exact unique Agent control unavailable after bounded semantic scroll")
    }

    private fun click(inst: Instrumentation, target: Target, sync: Boolean = true) {
        // A scroll target was acquired with a fresh pinned snapshot. Do not
        // downgrade to a cached accessibility tree before its single tap.
        val movementPin = target.viewport?.let { viewport ->
            AgentViewportPin(target.window, checkNotNull(target.pinnedWindowArea), viewport)
        }
        val ownerActivity = if (movementPin != null) checkNotNull(fixtureActivity) else null
        val ownerVm = if (movementPin != null) checkNotNull(fixtureVm) else null
        if (movementPin != null) {
            check(ownsAgentViewport(inst, checkNotNull(ownerActivity), checkNotNull(ownerVm))) {
                "Agent viewport owner changed before fresh tap observation"
            }
        }
        val current = checkNotNull(snapshot(inst, movementPin = movementPin)) {
            "No complete active owned window before tap"
        }
        check(current.id == target.window &&
            (target.pinnedWindowArea == null || current.area == target.pinnedWindowArea)) {
            "Refusing stale control in changed window"
        }
        val node = select(current, target.match, target.actionable) ?: error("Exact target disappeared before tap")
        target.requiredCompactLabel?.let { label ->
            check(ownsAgentViewport(inst, checkNotNull(fixtureActivity), checkNotNull(fixtureVm)) &&
                current.area == target.pinnedWindowArea &&
                compactStartNode(current, label, true, target.minTouchPx) === node) {
                "Canonical compact Start changed before tap"
            }
        }
        val freshBounds = bounds(node)
        check(freshBounds == target.area) { "Control moved before tap" }
        check(freshBounds.width() >= target.minTouchPx && freshBounds.height() >= target.minTouchPx) {
            "Refusing undersized Agent scroll control immediately before tap"
        }
        target.viewport?.let { viewport ->
            val scrollView = select(current, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                ?: error("Agent scroll surface missing immediately before tap")
            check(bounds(scrollView) == viewport && viewport.contains(bounds(node))) {
                "Refusing clipped or moved Agent viewport control"
            }
        }
        if (movementPin != null) {
            check(ownsAgentViewport(inst, checkNotNull(ownerActivity), checkNotNull(ownerVm))) {
                "Agent viewport owner changed before tap"
            }
            val active = checkNotNull(inst.uiAutomation.rootInActiveWindow)
            check(active.windowId == movementPin.windowId &&
                active.packageName?.toString() == current.packageName &&
                bounds(active) == movementPin.windowArea) {
                "Agent window changed before tap"
            }
        }
        touchMatchedControl(inst, target, current, node, movementPin, sync)
    }

    private fun activeSystemWindowBounds(inst: Instrumentation, window: ActiveWindow): Rect {
        val info = inst.uiAutomation.windows.filter { it.id == window.id && it.isActive }.singleOrNull()
            ?: error("No unique active Android window matches the complete owned snapshot")
        return Rect().also(info::getBoundsInScreen).apply {
            check(!isEmpty && contains(window.area)) { "Owned accessibility root outside its active Android window" }
        }
    }

    /**
     * Resolve the same fresh external action-bearing node to a unique real
     * Compose click/edit target. A descendant label is accepted only when the
     * immutable external snapshot proves it belongs to that action node.
     * Coordinate matching uses window-relative Compose pixels and the actual
     * active Android window's screen origin, not guessed display remapping.
     */
    private fun touchMatchedControl(
        inst: Instrumentation,
        target: Target,
        window: ActiveWindow,
        node: AccessibilityNodeInfo,
        movementPin: AgentViewportPin?,
        sync: Boolean
    ) {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val external = bounds(node)
        val min = maxOf(target.minTouchPx, minimumTouchPx(inst))
        val systemBounds = activeSystemWindowBounds(inst, window)
        check(ownsActivity(inst) && systemBounds.contains(external) &&
            external.width() >= min && external.height() >= min && node.isEnabled) {
            "Invalid or undersized actual target before matched touch"
        }
        check(if (target.actionable)
            node.isClickable && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            else node.isEditable) { "Expected actual clickable or editable target" }

        check(window.nodes.size == window.captured.size)
        val actionIndex = window.nodes.indexOfFirst { it === node }
        check(actionIndex >= 0) { "Action node absent from the immutable external capture" }
        fun belongsToAction(index: Int): Boolean {
            var current = index
            repeat(32) {
                if (current == actionIndex) return true
                val parent = window.captured[current].parentIndex
                if (parent == -1) return false
                check(parent in 0 until current)
                current = parent
            }
            return false
        }
        val members = window.nodes.indices.filter {
            belongsToAction(it) && target.match(window.nodes[it]) && fullyVisible(window, window.nodes[it])
        }
        check(members.isNotEmpty()) { "No exact external match inside its action target" }
        val originalEntry = window.captured[actionIndex]
        val stableTag = originalEntry.viewId?.substringAfterLast('/')?.takeIf { it.startsWith("silentexec_") }
        val labels = (members + actionIndex).distinct().flatMap { index ->
            listOfNotNull(window.captured[index].text, window.captured[index].description)
        }.filter { it.isNotBlank() }.distinct()
        check(stableTag != null || labels.isNotEmpty()) { "No exact identity for a root-mapped touch" }
        val identity = if (stableTag != null) hasTestTag(stableTag)
            else labels.map { hasText(it, substring = false) or hasContentDescription(it, substring = false) }
                .reduce { a, b -> a or b }
        val capability = if (target.actionable) hasClickAction() else hasSetTextAction()
        val collection = composeRule.onAllNodes(identity and capability)
        val candidates = collection.fetchSemanticsNodes()
        fun geometryMatches(rect: androidx.compose.ui.geometry.Rect): Boolean {
            // AccessibilityNodeInfo bounds are screen-relative. Compose's
            // boundsInWindow are pixels relative to the actual window origin.
            return kotlin.math.abs(rect.left + systemBounds.left - external.left) <= 2f &&
                kotlin.math.abs(rect.top + systemBounds.top - external.top) <= 2f &&
                kotlin.math.abs(rect.right + systemBounds.left - external.right) <= 2f &&
                kotlin.math.abs(rect.bottom + systemBounds.top - external.bottom) <= 2f
        }
        val matched = candidates.indices.filter { geometryMatches(candidates[it].boundsInWindow) }
        check(matched.size <= 1) { "Ambiguous Compose targets match the exact external action geometry" }
        fun report(method: String) {
            inst.sendStatus(2, Bundle().apply {
                val category = when {
                    target.settledModalTouchFallback -> "settled-modal"
                    target.requiredCompactLabel != null -> "pinned-start"
                    !target.actionable -> "editable"
                    movementPin != null -> "scroll-control"
                    else -> "owned-control"
                }
                putString("agent_fixture_touch", "touch_kind=$method,category=$category,window=${window.id}," +
                    "active_bounds=$systemBounds,target_bounds=$external,density=${activity.resources.displayMetrics.density}," +
                    "compose_candidates=${candidates.size},geometry_matches=${matched.size},sync_requested=$sync")
            })
        }
        fun revalidateExternal() {
            if (movementPin != null) check(ownsAgentViewport(inst, activity, vm))
            val latest = checkNotNull(snapshot(inst, movementPin = movementPin)) { "No complete fresh owned window before touch" }
            check(ownsActivity(inst) && latest.id == window.id && latest.area == window.area &&
                activeSystemWindowBounds(inst, latest) == systemBounds) { "Actual window changed before matched touch" }
            val fresh = select(latest, target.match, target.actionable) ?: error("Exact action disappeared before matched touch")
            val index = latest.nodes.indexOfFirst { it === fresh }
            check(index >= 0)
            val freshEntry = latest.captured[index]
            check(bounds(fresh) == external && fresh.isEnabled &&
                freshEntry.viewId == originalEntry.viewId && freshEntry.text == originalEntry.text &&
                freshEntry.description == originalEntry.description &&
                (if (target.actionable)
                    fresh.isClickable && fresh.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                 else fresh.isEditable)) { "Exact action identity or geometry changed before matched touch" }
            target.requiredCompactLabel?.let { label ->
                check(ownsAgentViewport(inst, activity, vm) &&
                    compactStartNode(latest, label, true, target.minTouchPx) === fresh)
            }
            target.viewport?.let { viewport ->
                val scrollView = select(latest, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: error("Pinned viewport disappeared before matched touch")
                check(bounds(scrollView) == viewport && viewport.contains(external))
            }
        }
        val index = matched.singleOrNull()
        if (index != null) {
            val semanticsId = candidates[index].id
            val control = collection[index]
            control.assertIsDisplayed().assertIsEnabled()
            if (target.actionable) control.assertHasClickAction()
            val visible = control.getBoundsInRoot()
            check(visible == control.getUnclippedBoundsInRoot() &&
                visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp) {
                "Matched Compose target clipped or below 48dp"
            }
            val density = activity.resources.displayMetrics.density
            check(kotlin.math.abs((visible.right - visible.left).value * density - external.width()) <= 2f &&
                kotlin.math.abs((visible.bottom - visible.top).value * density - external.height()) <= 2f) {
                "Matched Compose and Android touch dimensions disagree"
            }
            revalidateExternal()
            val latest = control.fetchSemanticsNode()
            check(latest.id == semanticsId && geometryMatches(latest.boundsInWindow) &&
                control.getBoundsInRoot() == visible && control.getUnclippedBoundsInRoot() == visible) {
                "Root-mapped Compose action changed immediately before physical touch"
            }
            report("root-mapped-touch")
            control.performTouchInput { click() }
            return
        }

        // Never guess a Compose target or use a raw fallback on the main page,
        // on an ambiguous match, after any touch, or without a previously
        // settled, distinct app-owned modal window. Native fallback is a
        // genuine touchscreen finger event in verified actual screen bounds.
        if (!target.settledModalTouchFallback || target.pinnedWindowArea == null ||
            candidates.size > 1 || target.viewport != null ||
            window.nodes.any { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }) {
            report("no-exact-compose-match")
            error("No unique geometry-matched Compose touch target")
        }
        revalidateExternal()
        check(activity.windowManager.currentWindowMetrics.bounds.contains(external)) {
            "Settled modal target outside actual activity screen bounds"
        }
        report("verified-modal-touchscreen-fallback")
        val down = SystemClock.uptimeMillis()
        val property = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val coordinates = MotionEvent.PointerCoords().apply {
                x = external.exactCenterX()
                y = external.exactCenterY()
                pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
                size = 1f
            }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1,
                arrayOf(property), arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                check(event.source == android.view.InputDevice.SOURCE_TOUCHSCREEN &&
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER)
                check(inst.uiAutomation.injectInputEvent(event, sync)) { "Modal touchscreen input not delivered" }
            } finally {
                event.recycle()
            }
        }
    }

    /**
     * Material dropdown opening can expose a clickable choice before its
     * animated geometry finishes settling. Require both exact menu choices
     * in a distinct, active owned popup for a continuous bounded interval.
     * No click or scroll occurs during acquisition; dispatch exactly once.
     */
    private fun clickSettledModeOption(inst: Instrumentation, label: String, other: String) {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val match: (AccessibilityNodeInfo) -> Boolean = { exact(it, label) }
        val otherMatch: (AccessibilityNodeInfo) -> Boolean = { exact(it, other) }
        val minTouch = minimumTouchPx(inst)
        val deadline = SystemClock.uptimeMillis() + 15_000
        data class MenuPin(val id: Int, val window: Rect, val choice: Rect, val alternate: Rect)
        var previous: MenuPin? = null
        var stableSince = 0L
        var consecutive = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val window = snapshot(inst)
            val current = if (window != null && ownsAgentViewport(inst, activity, vm) &&
                window.nodes.none { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }) {
                val node = select(window, match, true)
                val alternate = select(window, otherMatch, true)
                if (node != null && alternate != null) {
                    val a = bounds(node)
                    val b = bounds(alternate)
                    if (a.width() >= minTouch && a.height() >= minTouch &&
                        b.width() >= minTouch && b.height() >= minTouch &&
                        !Rect.intersects(a, b)) MenuPin(window.id, Rect(window.area), a, b) else null
                } else null
            } else null
            val now = SystemClock.uptimeMillis()
            if (current == null || current != previous) {
                stableSince = now
                consecutive = if (current == null) 0 else 1
            } else {
                consecutive++
            }
            previous = current
            if (current != null && consecutive >= 4 && now - stableSince >= 450) {
                // Preserve the final exact window/target/size check in click().
                check(ownsAgentViewport(inst, activity, vm)) { "Mode popup owner changed before tap" }
                val latest = checkNotNull(snapshot(inst)) { "Mode popup disappeared before tap" }
                check(latest.id == current.id && latest.area == current.window &&
                    latest.nodes.none { it.viewIdResourceName == "silentexec_agent_workspace_scroll" } &&
                    select(latest, otherMatch, true)?.let { bounds(it) } == current.alternate) {
                    "Mode popup changed before tap"
                }
                click(inst, Target(current.id, current.choice, match, true, minTouchPx = minTouch,
                    pinnedWindowArea = current.window, settledModalTouchFallback = true))
                return
            }
            SystemClock.sleep(150)
        }
        error("Exact mode popup did not settle before bounded tap")
    }

    /**
     * The permission hub is a Material ModalBottomSheet. Its visible skip
     * button can precede settled hit geometry. Require a stable, distinct
     * owned hub with its exact title and button before one physical tap.
     */
    private fun clickSettledPermissionSkip(
        inst: Instrumentation, activity: MainActivity, vm: SilentExecSessionViewModel,
        originWindow: Int, ar: Boolean
    ) {
        val title = if (ar) "مركز الصلاحيات والجاهزية" else "Permissions & System Readiness"
        val label = if (ar) "ليس الآن" else "Not now"
        val match: (AccessibilityNodeInfo) -> Boolean = { exact(it, label) }
        val min = minimumTouchPx(inst)
        val deadline = SystemClock.uptimeMillis() + 12_000
        data class HubPin(val id: Int, val area: Rect, val titleArea: Rect, val skipArea: Rect)
        fun ownedHub(): Boolean {
            if (fixtureActivity !== activity || fixtureVm !== vm || !ownsActivity(inst)) return false
            var visible = false
            inst.runOnMainSync {
                visible = vm.uiState.activeTab == AgentTab.AGENT && vm.uiState.showPermissionsHub &&
                    !vm.uiState.showEngineSwitcherSheet && !vm.uiState.accessibilityEnabled
            }
            return visible
        }
        fun sample(): HubPin? {
            if (!ownedHub()) return null
            val window = snapshot(inst) ?: return null
            if (window.id == originWindow ||
                window.nodes.any { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }) return null
            val header = select(window, { exact(it, title) }, false) ?: return null
            val skip = select(window, match, true) ?: return null
            val a = bounds(header)
            val b = bounds(skip)
            if (b.width() < min || b.height() < min || Rect.intersects(a, b)) return null
            return HubPin(window.id, Rect(window.area), a, b)
        }
        var previous: HubPin? = null
        var since = 0L
        var consecutive = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val current = sample()
            val now = SystemClock.uptimeMillis()
            if (current == null || current != previous) {
                since = now
                consecutive = if (current == null) 0 else 1
            } else consecutive++
            previous = current
            if (current != null && consecutive >= 4 && now - since >= 450) {
                check(sample() == current && ownedHub()) { "Permission hub changed before skip tap" }
                click(inst, Target(current.id, current.skipArea, match, true, minTouchPx = min,
                    pinnedWindowArea = current.area, settledModalTouchFallback = true))
                return
            }
            SystemClock.sleep(150)
        }
        error("Permission hub skip did not settle before bounded tap")
    }

    // Distinct actual UI path: the production LazyColumn already exposes a
    // stable item key. Scroll exactly once to that key using Compose's own
    // synchronized semantics and physically touch the unique enabled, fully
    // visible 48dp target. This proves the rendered workflow, not accessibility
    // provider discoverability. The external accessibility fixture is separate.

    private fun clickLabel(inst: Instrumentation, label: String, scroll: Boolean) {
        click(inst, awaitTarget(inst, { exact(it, label) }, actionable = true, scroll = scroll))
    }

    /**
     * This fixture crosses Chat/Agent routes using a real Compose touch on the
     * unique rendered tab, bracketed by complete, independently refreshed
     * Android accessibility snapshots. Unlike the old raw UiAutomation center
     * injection, Compose's test touch is mapped from the owning view's root.
     * It still exercises touch hit-testing, never a semantic performClick,
     * route assignment, or callback invocation. The core smoke independently
     * exercises physical ADB tab taps and their selected-state postconditions.
     */
    private fun tapTab(inst: Instrumentation, id: String) {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val expected = when (id) {
            "agent" -> AgentTab.AGENT
            "chat" -> AgentTab.CHAT
            else -> error("Unexpected Agent fixture tab")
        }
        val prior = if (expected == AgentTab.AGENT) AgentTab.CHAT else AgentTab.AGENT
        val tag = "silentexec_nav_$id"
        val priorTag = if (prior == AgentTab.CHAT) "silentexec_nav_chat" else "silentexec_nav_agent"
        inst.runOnMainSync { assertEquals("Initial fixture route", prior, vm.uiState.activeTab) }
        fun matchingTab(window: ActiveWindow, expectedTag: String, selected: Boolean): AccessibilityNodeInfo? {
            val node = select(window, {
                it.viewIdResourceName == expectedTag && it.isSelected == selected
            }, actionable = !selected) ?: return null
            val rect = bounds(node)
            val min = minimumTouchPx(inst)
            if (node.viewIdResourceName != expectedTag || node.isSelected != selected ||
                !fullyVisible(window, node) || !node.isEnabled ||
                (!selected && (!node.isClickable || !node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })) ||
                rect.width() < min || rect.height() < min) return null
            return node
        }
        val target = awaitTarget(inst, {
            it.viewIdResourceName == tag && !it.isSelected
        }, actionable = true, scroll = false)
        val before = checkNotNull(snapshot(inst)) { "No complete owned tab window before touch" }
        check(before.id == target.window && ownsActivity(inst))
        val external = checkNotNull(matchingTab(before, tag, selected = false)) { "Unselected destination tab missing" }
        checkNotNull(matchingTab(before, priorTag, selected = true)) { "Selected origin tab missing" }
        val externalRect = bounds(external)
        check(externalRect == target.area) { "Tab moved before touch" }

        // Independent real Compose node, same unique tag and geometry, no
        // clipped or undersized target. A touch uses its root-mapped position.
        check(composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size == 1)
        val control = composeRule.onNodeWithTag(tag, useUnmergedTree = true)
        control.assertIsDisplayed().assertIsEnabled().assertHasClickAction().assertIsNotSelected()
        val rect = control.getBoundsInRoot()
        check(rect == control.getUnclippedBoundsInRoot() &&
            rect.right - rect.left >= 48.dp && rect.bottom - rect.top >= 48.dp) {
            "Tab Compose bounds clipped or below 48dp"
        }
        val density = activity.resources.displayMetrics.density
        check(kotlin.math.abs((rect.right - rect.left).value * density - externalRect.width()) <= 2f &&
            kotlin.math.abs((rect.bottom - rect.top).value * density - externalRect.height()) <= 2f) {
            "Compose and Android tab dimensions disagree"
        }
        val fresh = checkNotNull(snapshot(inst))
        check(ownsActivity(inst) && fresh.id == before.id && fresh.area == before.area &&
            matchingTab(fresh, tag, selected = false)?.let(::bounds) == externalRect &&
            matchingTab(fresh, priorTag, selected = true) != null) {
            "Owned tab route or geometry changed immediately before touch"
        }
        inst.runOnMainSync { assertEquals(prior, vm.uiState.activeTab) }
        control.performTouchInput { click() }

        fun report(phase: String) {
            var actual = ""
            var heightDp = 0
            var review = false
            inst.runOnMainSync {
                actual = vm.uiState.activeTab.name
                heightDp = activity.resources.configuration.screenHeightDp
                review = vm.chatState.requiresComposerModeReview
            }
            inst.sendStatus(2, Bundle().apply {
                putString("agent_navigation_touch",
                    "$phase,from=${prior.name},to=${expected.name},actual=$actual," +
                        "height_dp=$heightDp,ime_visible=${keyboardTop(inst, activity) != null},review=$review," +
                        "tab_px=${externalRect.width()}x${externalRect.height()}")
            })
        }
        try {
            waitState(inst, "Physical tab touch must change the actual route") { vm.uiState.activeTab == expected }
            val deadline = SystemClock.uptimeMillis() + 12_000
            while (SystemClock.uptimeMillis() < deadline) {
                val after = snapshot(inst)
                if (after != null && after.id == before.id && after.area == before.area && ownsActivity(inst) &&
                    matchingTab(after, tag, selected = true) != null &&
                    matchingTab(after, priorTag, selected = false) != null) {
                    composeRule.onNodeWithTag(tag, useUnmergedTree = true).assertIsSelected()
                    report("refreshed-selected")
                    return
                }
                SystemClock.sleep(100)
            }
            error("Missing refreshed selected route after physical tab touch")
        } catch (failure: Throwable) {
            report("failed")
            throw failure
        }
    }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)


    private fun minimumTouchPx(inst: Instrumentation): Int =
        agentFixtureTouchPx(inst.targetContext.resources.displayMetrics.density)

    /**
     * The canonical Start is a pinned composer control, not a scroll target.
     * Require one exact tagged node and one visible localized label on that
     * node or its captured descendant; reject duplicate labels or scroll membership.
     */
    private fun compactStartNode(window: ActiveWindow, label: String, enabled: Boolean, min: Int): AccessibilityNodeInfo? {
        val captured = window.captured
        val tag = "silentexec_agent_compact_start"
        val index = captured.indices.filter { captured[it].viewId == tag }.singleOrNull() ?: return null
        val node = window.nodes[index]
        val entry = captured[index]
        val area = bounds(node)
        if (!entry.visible || entry.area != area.agentCapturedBounds() || !window.area.contains(area) ||
            area.width() < min || area.height() < min || node.isEnabled != enabled) return null
        if (enabled && (!node.isClickable || node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK })) return null
        val labelIndex = captured.indices.filter {
            val n = captured[it]
            n.visible && !n.area.empty && (n.text == label || n.description == label)
        }.singleOrNull() ?: return null
        if (!entry.area.contains(captured[labelIndex].area)) return null
        fun ancestry(from: Int): List<Int> {
            val chain = mutableListOf<Int>()
            var current = from
            while (current >= 0 && chain.size < 512) {
                if (current !in captured.indices || current in chain) return emptyList()
                chain.add(current)
                current = captured[current].parentIndex
            }
            return if (current == -1) chain else emptyList()
        }
        if (index !in ancestry(labelIndex)) return null
        val ancestors = ancestry(index)
        if (ancestors.isEmpty() || ancestors.any { captured[it].viewId == "silentexec_agent_workspace_scroll" }) return null
        val viewport = captured.filter { it.viewId == "silentexec_agent_workspace_scroll" && it.visible }
        if (viewport.size > 1 || viewport.any { it.area.intersects(entry.area) }) return null
        return node
    }

    private fun awaitPinnedCompactStart(inst: Instrumentation, label: String, enabled: Boolean): Target {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val min = minimumTouchPx(inst)
        val deadline = SystemClock.uptimeMillis() + 12_000
        val tag = "silentexec_agent_compact_start"
        data class StartProbe(val geometry: Triple<Int, Rect, Rect>?, val detail: String)
        fun observe(window: ActiveWindow?): StartProbe {
            if (window == null) return StartProbe(null, "complete=false")
            if (!ownsAgentViewport(inst, activity, vm)) return StartProbe(null, "owner=false")
            val tagged = window.captured.indices.filter { window.captured[it].viewId == tag }
            val labelCount = window.captured.count { n ->
                n.visible && !n.area.empty && (n.text == label || n.description == label)
            }
            val viewports = window.captured.filter {
                it.viewId == "silentexec_agent_workspace_scroll" && it.visible
            }.map { it.area }
            val detail = "window=${window.id},root=${window.area},minPx=$min,tagCount=${tagged.size}," +
                "labelCount=$labelCount,viewports=$viewports," + tagged.joinToString(";") { i ->
                    val entry = window.captured[i]
                    val target = window.nodes[i]
                    val rect = bounds(target)
                    "captured=${entry.area},live=$rect,visible=${entry.visible},enabled=${target.isEnabled}," +
                        "clickable=${target.isClickable},clickAction=${target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }}"
                }
            val node = compactStartNode(window, label, enabled, min)
            return StartProbe(node?.let { Triple(window.id, Rect(window.area), bounds(it)) }, detail)
        }
        var attempts = 0
        var lastCached = "not_sampled"
        var lastFresh = "not_sampled"
        var previous: Triple<Int, Rect, Rect>? = null
        fun report(result: String) {
            inst.sendStatus(2, Bundle().apply {
                putString("agent_compact_start_observation",
                    "$result,expectedEnabled=$enabled,attempts=$attempts,cached={$lastCached},fresh={$lastFresh}")
            })
        }
        while (SystemClock.uptimeMillis() < deadline) {
            attempts++
            if (attempts == 1) {
                // Diagnostic only: the provider cache can retain the enabled
                // state from the previous nonempty draft.
                lastCached = observe(captureWindow(inst, refreshOwnedNodes = false)).detail
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            val fresh = observe(snapshot(inst))
            lastFresh = fresh.detail
            val current = fresh.geometry
            if (current != null && current == previous) {
                report("verified_fresh_pinned_geometry")
                return Target(current.first, current.third,
                    { it.viewIdResourceName == tag },
                    enabled, minTouchPx = min, requiredCompactLabel = label, pinnedWindowArea = current.second)
            }
            previous = current
            SystemClock.sleep(120)
        }
        // Diagnostic only. Direct rendered geometry/state cannot replace
        // complete owned external Accessibility evidence or authorize a tap.
        val rendered = runCatching {
            check(ownsAgentViewport(inst, activity, vm))
            composeRule.waitForIdle()
            val found = composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            val count = found.fetchSemanticsNodes().size
            if (count != 1) "compose_count=$count" else {
                val node = found[0]
                val visible = node.getBoundsInRoot()
                val full = node.getUnclippedBoundsInRoot()
                val displayed = runCatching { node.assertIsDisplayed() }.isSuccess
                val enabledAssert = runCatching { node.assertIsEnabled() }.isSuccess
                val clickAssert = runCatching { node.assertHasClickAction() }.isSuccess
                "compose_count=1,displayed=$displayed,enabledAssert=$enabledAssert,clickAssert=$clickAssert," +
                    "visible=$visible,full=$full,unclipped=${visible == full}," +
                    "min48dp=${visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp}"
            }
        }.getOrDefault("compose_state_geometry_unproven")
        report("failed,$rendered")
        error("Canonical compact Start not uniquely visible with full touch target and expected enabled state ($rendered)")
    }

    private fun awaitInitialCompactSelectors(inst: Instrumentation, labels: List<String>) {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val min = minimumTouchPx(inst)
        val deadline = SystemClock.uptimeMillis() + 12_000
        val viewportTag = "silentexec_agent_workspace_scroll"
        data class SelectorProbe(val geometry: Pair<Int, List<Rect>>?, val detail: String)
        fun observe(window: ActiveWindow?): SelectorProbe {
            if (window == null) return SelectorProbe(null, "complete=false")
            if (!ownsAgentViewport(inst, activity, vm)) return SelectorProbe(null, "owner=false")
            val viewport = select(window, { it.viewIdResourceName == viewportTag }, false)
            val controls = labels.map { label -> select(window, { exact(it, label) }, true) }
            val vp = viewport?.let { bounds(it) }
            val rectangles = controls.map { node -> node?.let { bounds(it) } }
            // Numeric geometry and booleans only: never dump labels or tree text.
            val detail = "window=${window.id},root=${window.area},viewport=$vp,minPx=$min," +
                labels.indices.joinToString(";") { index ->
                    val exactCount = window.nodes.count { exact(it, labels[index]) }
                    val rectangle = rectangles[index]
                    "selector${index + 1}:exact=$exactCount,target=$rectangle," +
                        "contained=${rectangle != null && vp?.contains(rectangle) == true}," +
                        "full=${rectangle != null && rectangle.width() >= min && rectangle.height() >= min}"
                }
            val current = if (vp != null && rectangles.all { it != null }) {
                val full = rectangles.map { checkNotNull(it) }
                if (full.distinct().size == labels.size && full.all {
                    vp.contains(it) && it.width() >= min && it.height() >= min
                }) window.id to (listOf(Rect(window.area), vp) + full) else null
            } else null
            return SelectorProbe(current, detail)
        }
        var previous: Pair<Int, List<Rect>>? = null
        var attempts = 0
        var cachedPasses = 0
        var freshPasses = 0
        var lastCached = "not_sampled"
        var lastFresh = "not_sampled"
        fun report(result: String) {
            inst.sendStatus(2, Bundle().apply {
                putString("agent_initial_compact_selectors",
                    "$result,attempts=$attempts,cached_passes=$cachedPasses,fresh_passes=$freshPasses," +
                        "cached={$lastCached},fresh={$lastFresh}")
            })
        }
        while (SystemClock.uptimeMillis() < deadline) {
            attempts++
            val cached = observe(captureWindow(inst, refreshOwnedNodes = false))
            lastCached = cached.detail
            if (cached.geometry != null) cachedPasses++
            if (SystemClock.uptimeMillis() >= deadline) break
            // Initial visibility is an external Accessibility gate, not a
            // scroll operation. Refresh every owned node and require TWO
            // matching complete positive samples from the external provider
            // before asserting that all three controls coexist visibly.
            val fresh = observe(snapshot(inst))
            lastFresh = fresh.detail
            val current = fresh.geometry
            if (current != null) {
                freshPasses++
                if (current == previous) {
                    report("verified_fresh_geometry")
                    return
                }
            }
            previous = current
            SystemClock.sleep(120)
        }
        // Diagnostic only: independently inspect Compose's actual rendered
        // semantics and geometry. This cannot satisfy the external gate.
        val rendered = runCatching {
            check(ownsAgentViewport(inst, activity, vm))
            composeRule.waitForIdle()
            val viewport = composeRule.onNodeWithTag(viewportTag)
            check(composeRule.onAllNodesWithTag(viewportTag).fetchSemanticsNodes().size == 1)
            val area = viewport.getBoundsInRoot()
            labels.indices.joinToString(";") { index ->
                val match = hasContentDescription(labels[index], substring = false, ignoreCase = false) and
                    hasAnyAncestor(hasTestTag(viewportTag))
                val found = composeRule.onAllNodes(match, useUnmergedTree = true)
                val count = found.fetchSemanticsNodes().size
                if (count != 1) "selector${index + 1}:compose_count=$count"
                else {
                    val node = found[0]
                    val visible = node.getBoundsInRoot()
                    val full = node.getUnclippedBoundsInRoot()
                    val displayed = runCatching { node.assertIsDisplayed() }.isSuccess
                    val actionable = runCatching { node.assertIsEnabled().assertHasClickAction() }.isSuccess
                    "selector${index + 1}:compose_count=1,displayed=$displayed,actionable=$actionable," +
                        "viewport=$area,visible=$visible,full=$full,unclipped=${visible == full}," +
                        "min48dp=${visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp}," +
                        "contained=${visible.left >= area.left && visible.top >= area.top &&
                            visible.right <= area.right && visible.bottom <= area.bottom}"
                }
            }
        }.getOrDefault("compose_visibility_unproven")
        report("failed,$rendered")
        error("Compact model, mode and language controls not initially fully visible ($rendered)")
    }

    private fun checkTouchTarget(activity: MainActivity, target: Target) {
        val min = agentFixtureTouchPx(activity.resources.displayMetrics.density)
        val r = target.area
        assertTrue("Expected a fully visible 48dp target, got $r", r.width() >= min && r.height() >= min)
    }

    private fun keyboardTop(inst: Instrumentation, activity: MainActivity): Int? {
        var result: Int? = null
        inst.runOnMainSync {
            val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
            val bottom = insets?.getInsets(ime)?.bottom ?: 0
            if (insets?.isVisible(ime) == true && bottom > 0) {
                result = activity.windowManager.currentWindowMetrics.bounds.bottom - bottom
            }
        }
        return result
    }

    // The visible Stop text can be a descendant of the actionable TextButton.
    // Use the same complete-tree action resolution as the later real Stop tap;
    // additionally prove the exact captured label belongs to that control.
    private fun runningEvidenceGeometry(
        window: ActiveWindow,
        stopLabel: String,
        goal: String,
        minTouchPx: Int,
        statusMatch: (AccessibilityNodeInfo) -> Boolean
    ): List<Rect>? {
        val stop = select(window, { exact(it, stopLabel) }, actionable = true) ?: return null
        val stopArea = bounds(stop)
        if (stopArea.width() < minTouchPx || stopArea.height() < minTouchPx) return null
        val stopIndex = window.nodes.indexOfFirst { it === stop }.takeIf { it >= 0 } ?: return null
        val capturedStop = window.captured[stopIndex]
        if (!capturedStop.visible || capturedStop.area != stopArea.agentCapturedBounds()) return null
        val stopLabels = window.captured.indices.filter { index ->
            val entry = window.captured[index]
            entry.visible && (entry.text == stopLabel || entry.description == stopLabel) &&
                fullyVisible(window, window.nodes[index]) && exact(window.nodes[index], stopLabel) &&
                entry.area == bounds(window.nodes[index]).agentCapturedBounds() &&
                capturedStop.area.contains(entry.area)
        }.filter { index ->
            var current = index
            repeat(32) {
                if (current == stopIndex) return@filter true
                val parent = window.captured[current].parentIndex
                if (parent !in 0 until current) return@filter false
                current = parent
            }
            false
        }
        if (stopLabels.isEmpty()) return null
        val mission = select(window, { exact(it, goal) }, actionable = false) ?: return null
        val status = select(window, statusMatch, actionable = false) ?: return null
        val critical = listOf(stop) + stopLabels.map { window.nodes[it] } + listOf(mission, status)
        if (mission === stop || status === stop || mission === status) return null
        return critical.map { node ->
            val index = window.nodes.indexOfFirst { it === node }.takeIf { it >= 0 } ?: return null
            val area = bounds(node)
            if (!fullyVisible(window, node) || window.captured[index].area != area.agentCapturedBounds()) return null
            area
        }
    }

    /**
     * Opt-in evidence only for the isolated debug emulator. A real bitmap is
     * retained only between complete, matching owned-window snapshots whose
     * stage-specific predicates pass. This is not proof of real task execution.
     */
    private fun captureRc39UiEvidence(
        inst: Instrumentation,
        language: String,
        dark: Boolean,
        compact: Boolean,
        stage: String,
        criticalGeometry: ((ActiveWindow) -> List<Rect>?)? = null,
        verify: (ActiveWindow) -> Boolean
    ) {
        if (InstrumentationRegistry.getArguments().getString("captureRc39UiEvidence") != "true") return
        check(inst.targetContext.packageName == "com.silentexec.android.debug")
        check(language == "ar" || language == "en")
        check(stage in setOf("idle", "freeform-draft", "synthetic-recovery", "ime", "synthetic-running-stop"))
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        assertOffline(inst)
        val fontScale = Math.round(activity.resources.configuration.fontScale * 100)
        val name = "rc39-agent-$language-${if (dark) "dark" else "light"}-" +
            "${if (compact) "compact" else "tall"}-fs$fontScale-$stage.png"
        val failures = linkedMapOf<String, Int>()
        fun rejected(reason: String) {
            failures[reason] = (failures[reason] ?: 0) + 1
        }
        repeat(8) {
            val before = snapshot(inst)
            var beforeGeometry: List<Rect>? = null
            val reason = when {
                before == null -> "before_missing"
                !ownsAgentViewport(inst, activity, vm) -> "before_ownership"
                !verify(before) -> "before_stage"
                else -> {
                    beforeGeometry = if (criticalGeometry == null) emptyList() else criticalGeometry(before)
                    if (beforeGeometry == null) "before_critical_geometry" else null
                }
            }
            if (reason != null) {
                rejected(reason)
                SystemClock.sleep(150)
                return@repeat
            }
            checkNotNull(before)
            val bitmap = inst.uiAutomation.takeScreenshot()
            if (bitmap == null) {
                rejected("bitmap_missing")
                SystemClock.sleep(150)
                return@repeat
            }
            try {
                val after = snapshot(inst)
                val afterReason = when {
                    after == null -> "after_missing"
                    before.id != after.id || before.area != after.area ||
                        before.packageName != after.packageName -> "after_identity"
                    !ownsAgentViewport(inst, activity, vm) -> "after_ownership"
                    !verify(after) -> "after_stage"
                    else -> {
                        val afterGeometry = if (criticalGeometry == null) emptyList() else criticalGeometry(after)
                        when {
                            afterGeometry == null -> "after_critical_geometry"
                            beforeGeometry != afterGeometry -> "critical_geometry_changed"
                            else -> null
                        }
                    }
                }
                if (afterReason == null) {
                    assertOffline(inst)
                    File(inst.targetContext.filesDir, name).outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG write failed" }
                    }
                    return
                }
                rejected(afterReason)
            } finally {
                bitmap.recycle()
            }
            SystemClock.sleep(150)
        }
        val diagnostic = "$stage,failures=$failures"
        inst.sendStatus(2, Bundle().apply { putString("agent_evidence_observation", diagnostic) })
        error("Could not capture verified RC39 Agent evidence: $diagnostic")
    }

    private fun marker(inst: Instrumentation, language: String, dark: Boolean, phase: String) {
        assertOffline(inst)
        val value = "$language:${if (dark) "dark" else "light"}:$phase"
        inst.sendStatus(2, Bundle().apply { putString("agent_workspace", value) })
        Log.i("AgentWorkspaceFixture", "SILENTEXEC_AGENT_WORKSPACE $value")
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
    exactLabel: Boolean = false,
    exactLabelDescription: Boolean? = null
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
                        when (exactLabelDescription) {
                            true -> description == expected
                            false -> node.text?.toString() == expected
                            null -> node.text?.toString() == expected || description == expected
                        }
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
