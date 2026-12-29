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

/**
 * Real shell fixture: only synthetic local data, no model, no Accessibility
 * grant, no remote provider and no actual external action. The synthetic
 * running engine is installed solely for the Stop ownership assertion.
 */
/**
 * Immutable values captured during one complete owned-root traversal.
 * No AccessibilityNodeInfo handle is retained here; movement verification never
 * asks the provider for a child a second time. Live handles in ActiveWindow
 * remain for the existing fresh target/semantic scroll admission only.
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
        val requiredCompactLabel: String? = null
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
            val compact = checkNotNull(expectedCompactIme)
            val representativeLocale = InstrumentationRegistry.getArguments().getString("workspaceRepresentativeLocale")
            val languages = if (compact) {
                check(representativeLocale == null)
                listOf("en", "ar")
            } else {
                check(expectedScale == 1f && representativeLocale == (if (dark) "ar" else "en"))
                listOf(checkNotNull(representativeLocale))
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
                        assertEquals(compact, activity.resources.configuration.screenHeightDp in 1..400)
                    }
                    awaitPresent(inst) { it.text?.toString() == chatText }
                    tapTab(inst, "agent")
                    awaitPresent(inst) { exact(it, if (ar) "وكيل SilentExec" else "SilentExec Agent") }
                    waitState(inst, "Agent destination must require explicit draft choice") {
                        vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.requiresComposerModeReview &&
                        !vm.chatState.isAgentMode && vm.chatState.composerText == draft
                    }
                    assertAbsent(inst, "Ordinary chat history displayed in Agent") { it.text?.toString() == chatText }
                    assertIdle(inst, vm, draft)
                    val start = if (ar) "بدء المهمة" else "Start task"
                    if (compact) awaitPinnedCompactStart(inst, start, enabled = false)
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
                    if (compact) {
                        awaitPinnedCompactStart(inst, start, enabled = false)
                    } else {
                        val blockedSend = if (ar) "إرسال" else "Send"
                        val blockedDeadline = SystemClock.uptimeMillis() + 8_000
                        var sendBlocked = false
                        while (SystemClock.uptimeMillis() < blockedDeadline) {
                            val node = snapshot(inst)?.let { window -> select(window, { exact(it, blockedSend) }, false) }
                            if (node != null && !node.isEnabled) {
                                sendBlocked = true
                                break
                            }
                            SystemClock.sleep(100)
                        }
                        assertTrue("Mismatched current mode must disable Send", sendBlocked)
                        assertAbsent(inst, "Tall Agent must keep the original composer") {
                            it.viewIdResourceName == "silentexec_agent_compact_start"
                        }
                    }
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
                        awaitPinnedCompactStart(inst, start, enabled = true)
                        inst.runOnMainSync { vm.chatState.acceptComposerText("") }
                        awaitPinnedCompactStart(inst, start, enabled = false)
                        assertIdle(inst, vm, "")
                        inst.runOnMainSync { vm.chatState.acceptComposerText(draft) }
                        awaitPinnedCompactStart(inst, start, enabled = true)
                        assertIdle(inst, vm, draft)
                        marker(inst, language, dark, "compact-pinned-start-geometry")
                    }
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
                    clickLabel(inst, preview, scroll = false)
                    waitState(inst, "Preview selection did not update actual mode") {
                        vm.uiState.executionMode == com.silentexec.android.core.ExecutionMode.DRY_RUN &&
                        settings.executionMode == com.silentexec.android.core.ExecutionMode.DRY_RUN
                    }
                    clickLabel(inst, preview, scroll = true)
                    clickLabel(inst, interactive, scroll = false)
                    waitState(inst, "Interactive selection did not update actual mode") {
                        vm.uiState.executionMode == com.silentexec.android.core.ExecutionMode.INTERACTIVE &&
                        settings.executionMode == com.silentexec.android.core.ExecutionMode.INTERACTIVE
                    }
                    assertIdle(inst, vm, draft)
                    marker(inst, language, dark, "real-model-and-mode-controls")
                    inst.runOnMainSync { vm.chatState.acceptComposerText("") }
                    val suggestion = if (ar) "افتح YouTube" else "Open YouTube"
                    clickLabel(inst, suggestion, scroll = true)
                    waitState(inst, "Suggestion must fill, not send") { vm.chatState.composerText == suggestion }
                    assertIdle(inst, vm, suggestion)
                    marker(inst, language, dark, "suggestion-prefill-only")

                    // Generic command, missing model and absent real screen permission.
                    // Start must reach existing admission, then preserve exact draft.
                    inst.runOnMainSync { vm.chatState.acceptComposerText(draft) }
                    val screenDenied = if (ar) "التحكم بالشاشة غير متصل" else "Screen control is not connected"
                    val startControl = if (compact) awaitPinnedCompactStart(inst, start, enabled = true)
                        else awaitTarget(inst, { exact(it, start) }, actionable = true, scroll = true)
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
                    clickLabel(inst, if (ar) "ليس الآن" else "Not now", scroll = false)
                    waitState(inst, "Permission hub did not close") { !vm.uiState.showPermissionsHub }
                    assertOffline(inst)
                    marker(inst, language, dark, "permissions-hub-skip")

                    // Physically focus the editable field, check Android's real IME
                    // inset, Send hit target, hidden bottom nav, then dismiss.
                    val editable = awaitTarget(inst, { it.isEditable && it.text?.toString() == draft },
                        actionable = false, scroll = false)
                    click(inst, editable, sync = false)
                    val send = if (ar) "إرسال" else "Send"
                    val imeDeadline = SystemClock.uptimeMillis() + 12_000
                    var imeVerified = false
                    while (SystemClock.uptimeMillis() < imeDeadline) {
                        val top = keyboardTop(inst, activity)
                        // A complete snapshot of the active app is mandatory;
                        // do not mistake an inaccessible/foreign keyboard window for hidden navigation.
                        val window = snapshot(inst)
                        val field = window?.let { select(it, { n -> n.isEditable && n.text?.toString() == draft }, false) }
                        val control = window?.let {
                            if (compact) compactStartNode(it, start, true, minimumTouchPx(inst))
                            else select(it, { n -> n.contentDescription?.toString() == send }, true)
                        }
                        val navVisible = window?.nodes?.any {
                            it.isVisibleToUser && !bounds(it).isEmpty && it.viewIdResourceName == "silentexec_nav_agent"
                        }
                        if (top != null && window != null && field != null && control != null && navVisible == false) {
                            val fieldBounds = bounds(field)
                            val target = bounds(control)
                            val min = 48 * activity.resources.displayMetrics.density
                            if (!fieldBounds.isEmpty && fieldBounds.bottom <= top + 2 &&
                                !target.isEmpty && target.bottom <= top + (if (compact) 0 else 2) &&
                                target.width() + 2 >= min && target.height() + 2 >= min) {
                                imeVerified = true
                                break
                            }
                        }
                        SystemClock.sleep(100)
                    }
                    assertTrue("Agent composer action must remain fully above the visible keyboard", imeVerified)
                    expectedCompactIme?.let { expected ->
                        inst.runOnMainSync {
                            val actual = activity.resources.configuration.screenHeightDp in 1..400
                            assertEquals("Test did not exercise requested compact IME branch", expected, actual)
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
                    awaitTarget(inst, { exact(it, fixtureGoal) }, actionable = false, scroll = true)
                    tapTab(inst, "chat")
                    waitState(inst, "Chat destination lost current Agent run") {
                        vm.uiState.activeTab == AgentTab.CHAT && vm.activeEngine === engine && vm.uiState.isRunning &&
                        vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    awaitPresent(inst) { it.text?.toString() == chatText }
                    assertAbsent(inst, "Mission displayed in Chat surface") { it.text?.toString() == fixtureGoal }
                    val stop = if (ar) "إيقاف مهمة الوكيل" else "Stop agent task"
                    clickLabel(inst, stop, scroll = false)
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


    @Test
    fun compactLargeTextRunningChatGeometryAndStopDiagnostic() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        val settings = AppSettings(ctx)
        val ui = inst.uiAutomation
        val oldFlags = ui.serviceInfo.flags
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldMode = settings.executionMode
        val oldOnboarding = settings.onboardingReadinessShown
        val draft = "Read the local fixture screen label"
        val chatText = "Synthetic chat history en"
        val fixtureGoal = "Isolated stop fixture en"
        val stopLabel = "Stop agent task"
        fun report(kind: String, value: String) {
            assertOffline(inst)
            inst.sendStatus(2, Bundle().apply { putString(kind, value) })
        }
        try {
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE
            settings.activeModelFile = "workspace-running-chat-missing-${java.util.UUID.randomUUID()}.gguf"
            settings.onboardingReadinessShown = true
            assertOffline(inst)
            withFixtureLocale(inst, "en") {
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                fixtureActivity = activity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        fixtureVm = vm
                    }
                    waitState(inst, "History hydration required") { vm.chatState.historyLoaded }
                    val message = ChatMessage(role = ChatRole.USER, content = chatText)
                    var sessionId = ""
                    inst.runOnMainSync {
                        check(!vm.uiState.isArabic && activity.resources.configuration.locales[0].language == "en")
                        check(activity.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_LTR)
                        check(kotlin.math.abs(activity.resources.configuration.fontScale - 1.3f) < 0.015f)
                        check(activity.resources.configuration.screenHeightDp in 1..400)
                        check(!vm.uiState.showEngineSwitcherSheet && vm.chatState.messages.isEmpty() &&
                            vm.chatState.pendingAttachments.isEmpty())
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.themeMode = ThemeMode.LIGHT
                        vm.chatState.chooseComposerMode(true)
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.messages.add(message)
                        vm.chatState.acceptComposerText(draft)
                        sessionId = vm.chatState.activeSessionId
                    }
                    assertIdle(inst, vm, draft)
                    check(sessionId.isNotBlank())
                    val engine = com.silentexec.android.exec.AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN },
                        observer = com.silentexec.android.exec.ScreenObserver {
                            com.silentexec.android.exec.ScreenObservation("isolated.fixture", emptyList())
                        },
                        customDecider = { error("Diagnostic must never infer") },
                        verifiedPerformer = { _, _ -> error("Diagnostic must never dispatch") }
                    )
                    inst.runOnMainSync {
                        vm.uiState.traceItems.add(com.silentexec.android.ui.TraceItem.UserGoal(text = fixtureGoal))
                        vm.activeEngine = engine
                        vm.uiState.runningSessionId = sessionId
                        vm.uiState.isRunning = true
                    }
                    awaitTarget(inst, { exact(it, fixtureGoal) }, actionable = false, scroll = true)
                    tapTab(inst, "chat")
                    waitState(inst, "Running Chat destination not retained") {
                        vm.uiState.activeTab == AgentTab.CHAT && vm.activeEngine === engine && vm.uiState.isRunning &&
                            vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    var renderedModelLabel = ""
                    inst.runOnMainSync { renderedModelLabel = vm.uiState.activeProviderLabel.ifBlank { "Choose model" } }
                    data class ChatGeometry(
                        val window: Int, val root: AgentCapturedBounds,
                        val regions: List<String>, val gap: Int,
                        val messageVisible: Boolean, val missionVisible: Boolean,
                        val stop: Rect?, val stopEligible: Boolean, val keyboardHidden: Boolean,
                        val toolbarFull: Boolean, val inlineStop: Boolean, val reviewFull: Boolean,
                        val headerBottom: Int?, val reviewTop: Int?, val messageBounds: AgentCapturedBounds?
                    )
                    fun stateMatches(running: Boolean): Boolean {
                        var matches = false
                        inst.runOnMainSync {
                            matches = vm.uiState.activeTab == AgentTab.CHAT && vm.chatState.activeSessionId == sessionId &&
                                vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft &&
                                vm.chatState.messages.size == 1 && vm.chatState.messages.singleOrNull()?.id == message.id &&
                                vm.chatState.messages.singleOrNull()?.content == chatText &&
                                vm.chatState.messages.singleOrNull()?.role == ChatRole.USER &&
                                vm.chatState.pendingAttachments.isEmpty() && vm.activeAgentJob == null &&
                                !vm.chatState.isStreaming && !vm.chatState.isModelLoading && !vm.agentModelWork.hasOutstandingWork() &&
                                !vm.uiState.showPermissionsHub && !vm.uiState.showEngineSwitcherSheet &&
                                (if (running) vm.activeEngine === engine && vm.uiState.isRunning && vm.uiState.runningSessionId == sessionId
                                else vm.activeEngine == null && !vm.uiState.isRunning && vm.uiState.runningSessionId == null)
                        }
                        return matches && TaskStateStore.load(ctx) == null
                    }
                    fun stateRow(phase: String) {
                        var scalar = ""
                        inst.runOnMainSync {
                            scalar = "session=${if (vm.chatState.activeSessionId == sessionId) 1 else 0}," +
                                "message=${if (vm.chatState.messages.size == 1 && vm.chatState.messages.singleOrNull()?.id == message.id &&
                                    vm.chatState.messages.singleOrNull()?.content == chatText && vm.chatState.messages.singleOrNull()?.role == ChatRole.USER) 1 else 0}," +
                                "draft=${if (vm.chatState.composerText == draft && vm.chatState.requiresComposerModeReview) 1 else 0}," +
                                "chatTab=${if (vm.uiState.activeTab == AgentTab.CHAT) 1 else 0}," +
                                "running=${if (vm.uiState.isRunning) 1 else 0}," +
                                "exactEngine=${if (vm.activeEngine === engine) 1 else 0},retired=${if (vm.activeEngine == null &&
                                    vm.activeAgentJob == null && vm.uiState.runningSessionId == null) 1 else 0}"
                        }
                        report("agent_running_chat_state", "$phase,$scalar,checkpointNull=${if (TaskStateStore.load(ctx) == null) 1 else 0}")
                    }
                    fun safeWindow(id: Int): Boolean {
                        val windows = ui.windows
                        if (windows.isEmpty() || windows.size > 16 || windows.map { it.id }.distinct().size != windows.size) return false
                        val active = windows.singleOrNull { it.isActive && it.isFocused &&
                            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.id == id && it.root?.packageName?.toString() == ctx.packageName } ?: return false
                        return windows.all {
                            if (it.id == active.id) true else {
                                val pkg = it.root?.packageName?.toString()
                                !it.isActive && !it.isFocused &&
                                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                                    pkg in setOf("android", "com.android.systemui")
                            }
                        }
                    }
                    fun observe(): ChatGeometry? {
                        assertOffline(inst)
                        val hidden = keyboardTop(inst, activity) == null
                        val window = snapshot(inst) ?: return null
                        val root = window.area.agentCapturedBounds()
                        val visible = window.captured.filter { it.visible && root.contains(it.area) }
                        fun exactCaptured(n: AgentCapturedNode, label: String) = n.text == label || n.description == label
                        fun region(name: String, entries: List<AgentCapturedNode>): String {
                            val rects = entries.map { it.area }.distinct()
                            val box = if (rects.isEmpty()) "NONE" else
                                "${rects.minOf { it.left }}:${rects.minOf { it.top }}:${rects.maxOf { it.right }}:${rects.maxOf { it.bottom }}"
                            return "$name=${rects.size}:$box"
                        }
                        val toolbar = visible.filter { exactCaptured(it, "Chat History") || exactCaptured(it, "New Chat") ||
                            exactCaptured(it, "More chat options") }
                        val context = visible.filter { exactCaptured(it, "Context") || it.text?.startsWith("Active:") == true }
                        val review = visible.filter { exactCaptured(it, "Choose a destination for this draft before sending. Its text is unchanged.") ||
                            exactCaptured(it, "Choose Chat for restored draft") || exactCaptured(it, "Choose Agent for restored draft") }
                        val nav = visible.filter { it.viewId in setOf("silentexec_nav_chat", "silentexec_nav_agent",
                            "silentexec_nav_models", "silentexec_nav_settings") }
                        val editable = window.nodes.withIndex().filter { (_, node) -> node.isEditable && node.text?.toString() == draft }
                            .map { window.captured[it.index] }.filter { it in visible }
                        val msg = visible.filter { exactCaptured(it, chatText) }
                        val mission = visible.filter { exactCaptured(it, fixtureGoal) }
                        val stopNodes = visible.filter { exactCaptured(it, stopLabel) }
                        // No generic scroll action. These are merely passive candidate bounds,
                        // not an identified Chat LazyColumn when no exact message is visible.
                        val scrollCandidates = window.nodes.withIndex().filter { (_, node) -> node.isScrollable }
                            .map { window.captured[it.index] }.filter { it in visible }
                        val stopNode = select(window, { exact(it, stopLabel) }, true)
                        val stop = stopNode?.let { bounds(it) }
                        val minimumTouch = minimumTouchPx(inst)
                        fun fullTargets(labels: List<String>): List<Rect>? {
                            val targets = labels.map { label ->
                                val node = select(window, { exact(it, label) }, true) ?: return null
                                val rect = bounds(node)
                                if (!window.area.contains(rect) || rect.width() < minimumTouch ||
                                    rect.height() < minimumTouch) return null
                                rect
                            }
                            if (targets.indices.any { i ->
                                    (0 until i).any { j -> Rect.intersects(targets[i], targets[j]) }
                                }) return null
                            return targets
                        }
                        // Preserve the existing four toolbar targets and the two explicit
                        // review choices; do not interact with any during the inert run.
                        val toolbarTargets = fullTargets(listOf("Chat History", renderedModelLabel, "More chat options", "New Chat"))
                        val reviewTargets = fullTargets(listOf("Choose Chat for restored draft", "Choose Agent for restored draft"))
                        val eligible = stop != null && stop.width() >= minimumTouch && stop.height() >= minimumTouch &&
                            stopNodes.map { it.area }.distinct().size == 1
                        val inlineStop = eligible && stop != null && toolbarTargets != null &&
                            toolbarTargets.all { target ->
                                !Rect.intersects(stop, target) && stop.centerY() in target.top until target.bottom
                            }
                        val bottomOfHeader = toolbarTargets?.maxOfOrNull { it.bottom }?.let { toolbarBottom ->
                            maxOf(toolbarBottom, context.maxOfOrNull { it.area.bottom } ?: toolbarBottom)
                        }
                        val topOfReview = review.minOfOrNull { it.area.top }
                        val gap = if (bottomOfHeader != null && topOfReview != null) topOfReview - bottomOfHeader else Int.MIN_VALUE
                        // A clipped fragment is not evidence of readable history.
                        // Require the single exact synthetic label inside the
                        // available header-to-review message viewport, and later
                        // compare its dimensions to the stopped state.
                        val readableMessage = msg.map { it.area }.distinct().singleOrNull()?.takeIf { area ->
                            !area.empty && context.isNotEmpty() &&
                                review.any { exactCaptured(it, "Choose a destination for this draft before sending. Its text is unchanged.") } &&
                                bottomOfHeader != null && topOfReview != null &&
                                area.top >= bottomOfHeader && area.bottom <= topOfReview
                        }
                        return ChatGeometry(window.id, root,
                            listOf(region("toolbar", toolbar), region("context", context), region("review", review),
                                region("composer", editable), region("nav", nav), region("stopLabel", stopNodes),
                                region("message", msg), region("mission", mission), region("scrollCandidates", scrollCandidates)),
                            gap, readableMessage != null, mission.isNotEmpty(), stop, eligible, hidden,
                            toolbarTargets != null, inlineStop, reviewTargets != null,
                            bottomOfHeader, topOfReview, readableMessage)
                    }
                    fun sameMessageSize(a: ChatGeometry, b: ChatGeometry): Boolean {
                        val first = a.messageBounds ?: return false
                        val second = b.messageBounds ?: return false
                        return !first.empty && !second.empty &&
                            first.right - first.left == second.right - second.left &&
                            first.bottom - first.top == second.bottom - second.top
                    }
                    fun row(phase: String, sample: ChatGeometry) {
                        val stop = sample.stop?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE"
                        val message = sample.messageBounds?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE"
                        report("agent_running_chat_geometry",
                            "$phase,window=${sample.window},root=${sample.root.left}:${sample.root.top}:${sample.root.right}:${sample.root.bottom}," +
                                "gap=${sample.gap},message=${if (sample.messageVisible) 1 else 0},mission=${if (sample.missionVisible) 1 else 0}," +
                                "stopFull=${if (sample.stopEligible) 1 else 0},imeHidden=${if (sample.keyboardHidden) 1 else 0},stop=$stop," +
                                "toolbarFull=${if (sample.toolbarFull) 1 else 0},inlineStop=${if (sample.inlineStop) 1 else 0},reviewFull=${if (sample.reviewFull) 1 else 0}," +
                                "gapTop=${sample.headerBottom ?: -1},gapBottom=${sample.reviewTop ?: -1},messageRect=$message," +
                                sample.regions.joinToString(","))
                    }
                    fun stable(phase: String, running: Boolean, emit: Boolean = true): ChatGeometry? {
                        val until = SystemClock.uptimeMillis() + 5_000
                        var previous: ChatGeometry? = null
                        for (index in 0 until 12) {
                            if (SystemClock.uptimeMillis() >= until) break
                            if (!stateMatches(running)) return null
                            val current = observe()
                            if (current != null) {
                                if (emit) row(phase, current)
                                if (current == previous && current.keyboardHidden) return current
                            }
                            previous = current
                            SystemClock.sleep(120)
                        }
                        return null
                    }
                    // Exercise the real app-owned History drawer without mutating
                    // the draft or synthetic task. The old global Stop must be
                    // available while the drawer obscures the conversation.
                    fun ownedRunningWindow(root: AgentCapturedBounds, id: Int): ActiveWindow? {
                        assertOffline(inst)
                        if (!stateMatches(true) || keyboardTop(inst, activity) != null || !safeWindow(id)) return null
                        val fresh = snapshot(inst) ?: return null
                        return fresh.takeIf { it.id == id && it.area.agentCapturedBounds() == root }
                    }
                    fun fullStop(window: ActiveWindow): Rect? {
                        val node = select(window, { exact(it, stopLabel) }, true) ?: return null
                        val rect = bounds(node)
                        return rect.takeIf { window.area.contains(it) && it.width() >= minimumTouchPx(inst) &&
                            it.height() >= minimumTouchPx(inst) }
                    }
                    fun openDrawerGlobalStop(initial: ChatGeometry): Rect? {
                        val w = ownedRunningWindow(initial.root, initial.window) ?: return null
                        val history = select(w, { exact(it, "Chat History") }, true) ?: return null
                        val hr = bounds(history)
                        if (hr.width() < minimumTouchPx(inst) || hr.height() < minimumTouchPx(inst) ||
                            fullStop(w) != initial.stop || !safeWindow(w.id) || !stateMatches(true) ||
                            keyboardTop(inst, activity) != null) return null
                        val active = ui.rootInActiveWindow ?: return null
                        if (active.windowId != w.id || active.packageName?.toString() != ctx.packageName ||
                            bounds(active) != w.area || bounds(history) != hr) return null
                        tap(inst, history, sync = false)
                        val until = SystemClock.uptimeMillis() + 5_000
                        var previous: Rect? = null
                        while (SystemClock.uptimeMillis() < until) {
                            val open = ownedRunningWindow(initial.root, initial.window)
                            val entry = open?.let { select(it, { n -> exact(n, "+ New Chat") }, true) }
                            val scrim = open?.let { select(it, { n -> exact(n, "Close navigation menu") }, true) }
                                ?.takeIf { exact(it, "Close navigation menu") }
                            val stop = open?.let { fullStop(it) }
                            val scrimBounds = scrim?.let { bounds(it) }
                            val globalOutside = open != null && entry != null && scrimBounds != null && stop != null &&
                                stop != initial.stop && open.area.contains(scrimBounds) &&
                                scrimBounds.width() >= minimumTouchPx(inst) && scrimBounds.height() >= minimumTouchPx(inst) &&
                                stop.bottom <= scrimBounds.top && bounds(entry).top >= stop.bottom
                            if (globalOutside && stop == previous) return stop
                            previous = if (globalOutside) stop else null
                            SystemClock.sleep(100)
                        }
                        return null
                    }
                    fun closeDrawer(initial: ChatGeometry, globalStop: Rect): Boolean {
                        val w = ownedRunningWindow(initial.root, initial.window) ?: return false
                        val scrim = select(w, { exact(it, "Close navigation menu") }, true) ?: return false
                        val scrimBounds = bounds(scrim)
                        if (!exact(scrim, "Close navigation menu") || scrim.windowId != w.id ||
                            scrim.packageName?.toString() != ctx.packageName || !scrim.isClickable || !scrim.isEnabled ||
                            !scrim.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } ||
                            !w.area.contains(scrimBounds) || scrimBounds.width() < minimumTouchPx(inst) ||
                            scrimBounds.height() < minimumTouchPx(inst) || globalStop.bottom > scrimBounds.top ||
                            fullStop(w) != globalStop ||
                            !safeWindow(w.id) || !stateMatches(true) || keyboardTop(inst, activity) != null) return false
                        // The semantic action is bound to the unique owned scrim,
                        // not an arbitrary coordinate that may hit a history row.
                        val active = ui.rootInActiveWindow ?: return false
                        if (active.windowId != w.id || active.packageName?.toString() != ctx.packageName ||
                            bounds(active) != w.area || bounds(scrim) != scrimBounds ||
                            !exact(scrim, "Close navigation menu") || scrim.windowId != w.id ||
                            scrim.packageName?.toString() != ctx.packageName ||
                            !scrim.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false
                        val until = SystemClock.uptimeMillis() + 5_000
                        var drawerGone = false
                        while (SystemClock.uptimeMillis() < until) {
                            val closed = ownedRunningWindow(initial.root, initial.window)
                            if (closed != null && closed.nodes.none { n -> fullyVisible(closed, n) &&
                                    (exact(n, "+ New Chat") || exact(n, "Close navigation menu")) }) {
                                drawerGone = true
                                break
                            }
                            SystemClock.sleep(100)
                        }
                        return drawerGone && stable("PRE", true, emit = false)?.let { it.inlineStop && it.toolbarFull &&
                            it.reviewFull && it.messageVisible && it.stop == initial.stop && sameMessageSize(initial, it) } == true
                    }
                    stateRow("PRE")
                    if (!stateMatches(true)) {
                        report("agent_running_chat_result", "PRE_STATE_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    val initial = stable("PRE", true)
                    if (initial == null || !initial.messageVisible || initial.missionVisible || !initial.stopEligible ||
                        !initial.toolbarFull || !initial.inlineStop || !initial.reviewFull) {
                        report("agent_running_chat_result", "PRE_WINDOW_OR_STOP_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    report("agent_drawer_stop_state", "CLOSED_INLINE")
                    val globalStop = openDrawerGlobalStop(initial)
                    if (globalStop == null) {
                        report("agent_running_chat_result", "PRE_DRAWER_GLOBAL_STOP_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    report("agent_drawer_stop_state", "OPEN_GLOBAL")
                    if (!closeDrawer(initial, globalStop)) {
                        report("agent_running_chat_result", "PRE_DRAWER_RECLOSED_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    report("agent_drawer_stop_state", "RECLOSED_INLINE")
                    val before = stable("PRE", true)
                    if (before == null || !before.messageVisible || before.missionVisible || !before.stopEligible ||
                        !before.toolbarFull || !before.inlineStop || !before.reviewFull || !sameMessageSize(initial, before)) {
                        report("agent_running_chat_result", "PRE_WINDOW_OR_STOP_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    assertOffline(inst)
                    if (!stateMatches(true)) {
                        report("agent_running_chat_result", "PRE_STATE_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    val fresh = observe()
                    if (fresh == null || fresh != before || fresh.stop == null || !fresh.stopEligible || !fresh.keyboardHidden ||
                        !safeWindow(fresh.window)) {
                        report("agent_running_chat_result", "PRE_WINDOW_CHANGED")
                        return@withFixtureLocale
                    }
                    // Reacquire exact owned Stop immediately before its single use.
                    val current = snapshot(inst)
                    val stopNode = current?.let { select(it, { n -> exact(n, stopLabel) }, true) }
                    if (current == null || current.id != fresh.window || current.area.agentCapturedBounds() != fresh.root ||
                        stopNode == null || bounds(stopNode) != fresh.stop ||
                        bounds(stopNode).width() < minimumTouchPx(inst) || bounds(stopNode).height() < minimumTouchPx(inst)) {
                        report("agent_running_chat_result", "PRE_WINDOW_CHANGED")
                        return@withFixtureLocale
                    }
                    // Recheck the exact inert run and window after selecting Stop;
                    // no telemetry or unrelated input between these guards and tap.
                    assertOffline(inst)
                    if (!stateMatches(true) || keyboardTop(inst, activity) != null || !safeWindow(current.id)) {
                        report("agent_running_chat_result", "PRE_WINDOW_CHANGED")
                        return@withFixtureLocale
                    }
                    val activeRoot = ui.rootInActiveWindow
                    if (activeRoot == null || activeRoot.windowId != current.id ||
                        activeRoot.packageName?.toString() != ctx.packageName ||
                        bounds(activeRoot) != current.area || bounds(stopNode) != fresh.stop) {
                        report("agent_running_chat_result", "PRE_WINDOW_CHANGED")
                        return@withFixtureLocale
                    }
                    tap(inst, stopNode, sync = false)
                    val until = SystemClock.uptimeMillis() + 12_000
                    while (!stateMatches(false) && SystemClock.uptimeMillis() < until) SystemClock.sleep(100)
                    stateRow("POST")
                    if (!stateMatches(false)) {
                        report("agent_running_chat_result", "STOP_STATE_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    val after = stable("POST", false)
                    if (after == null || after.window != before.window || after.missionVisible || after.stop != null || !after.messageVisible ||
                        after.root != before.root || !sameMessageSize(before, after) ||
                        !after.toolbarFull || after.inlineStop || !after.reviewFull ||
                        !stateMatches(false) || keyboardTop(inst, activity) != null || !safeWindow(after.window)) {
                        report("agent_running_chat_result", "STOP_RETIRED_CHAT_VISIBILITY_NOT_PROVEN")
                        return@withFixtureLocale
                    }
                    report("agent_running_chat_result", if (before.messageVisible) "RUNNING_AND_STOPPED_CHAT_VISIBLE"
                        else "RUNNING_CHAT_HIDDEN_STOP_RESTORED")
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                    fixtureActivity = null
                    fixtureVm = null
                    assertOffline(inst)
                }
            }
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = oldFlags }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.executionMode = oldMode
            settings.onboardingReadinessShown = oldOnboarding
        }
    }

    @Test
    fun runningChatStopPlacementFallbacks() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        val args = InstrumentationRegistry.getArguments()
        val language = args.getString("stop_language") ?: error("Missing locale")
        val profile = args.getString("stop_profile") ?: error("Missing profile")
        val scenario = args.getString("stop_scenario") ?: error("Missing scenario")
        check(language in setOf("en", "ar") && profile in setOf("wide", "minimum", "narrow"))
        check(if (profile == "wide") scenario in setOf("partial", "ime", "tabs") else scenario in setOf("geometry", "ime_fallback", "ime_diagnostic", "ime_relocation"))
        val ar = language == "ar"
        val expectedFont = if (profile == "minimum") 2.0f else 1.3f
        val settings = AppSettings(ctx)
        val ui = inst.uiAutomation
        val oldFlags = ui.serviceInfo.flags
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldMode = settings.executionMode
        val oldOnboarding = settings.onboardingReadinessShown
        val draft = if (ar) "اقرأ تسمية الشاشة" else "Read screen label"
        val chatText = if (ar) "سجل تجريبي" else "History fixture"
        val fixtureGoal = if (ar) "مهمة تجريبية" else "Isolated fixture goal"
        val stopLabel = if (ar) "إيقاف مهمة الوكيل" else "Stop agent task"
        fun marker(value: String) {
            assertOffline(inst)
            inst.sendStatus(2, Bundle().apply { putString("agent_stop_fallback", "$language,$profile,$scenario,$value") })
        }
        fun scalar(value: String) {
            assertOffline(inst)
            inst.sendStatus(2, Bundle().apply { putString("agent_stop_fallback_geometry", "$language,$profile,$scenario,$value") })
        }
        try {
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = com.silentexec.android.core.ExecutionMode.INTERACTIVE
            settings.activeModelFile = "workspace-stop-fallback-missing-${java.util.UUID.randomUUID()}.gguf"
            settings.onboardingReadinessShown = true
            assertOffline(inst)
            withFixtureLocale(inst, language) {
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                fixtureActivity = activity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        fixtureVm = vm
                    }
                    waitState(inst, "History hydration required") { vm.chatState.historyLoaded }
                    val message = ChatMessage(role = ChatRole.USER, content = chatText)
                    var sessionId = ""
                    inst.runOnMainSync {
                        val config = activity.resources.configuration
                        check(vm.uiState.isArabic == ar && config.locales[0].language == language)
                        check(config.layoutDirection == if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR)
                        check(kotlin.math.abs(config.fontScale - expectedFont) < 0.015f)
                        check(config.screenHeightDp in 1..400)
                        check(when (profile) {
                            "wide" -> config.screenWidthDp >= 440
                            "minimum" -> config.screenWidthDp in 360..362
                            else -> config.screenWidthDp in 1..359
                        }) { "Requested width band not exercised" }
                        check(!vm.uiState.showEngineSwitcherSheet && vm.chatState.messages.isEmpty() &&
                            vm.chatState.pendingAttachments.isEmpty())
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.themeMode = ThemeMode.LIGHT
                        vm.chatState.chooseComposerMode(true)
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.messages.add(message)
                        vm.chatState.acceptComposerText(draft)
                        sessionId = vm.chatState.activeSessionId
                    }
                    assertIdle(inst, vm, draft)
                    val engine = com.silentexec.android.exec.AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = com.silentexec.android.core.ExecutionMode.DRY_RUN },
                        observer = com.silentexec.android.exec.ScreenObserver {
                            com.silentexec.android.exec.ScreenObservation("isolated.fixture", emptyList())
                        },
                        customDecider = { error("Fallback fixture must never infer") },
                        verifiedPerformer = { _, _ -> error("Fallback fixture must never dispatch") }
                    )
                    inst.runOnMainSync {
                        vm.uiState.traceItems.add(com.silentexec.android.ui.TraceItem.UserGoal(text = fixtureGoal))
                        vm.activeEngine = engine
                        vm.uiState.runningSessionId = sessionId
                        vm.uiState.isRunning = true
                    }
                    fun matches(tab: AgentTab, review: Boolean, running: Boolean = true): Boolean {
                        var ok = false
                        inst.runOnMainSync {
                            ok = vm.uiState.activeTab == tab && vm.chatState.activeSessionId == sessionId &&
                                vm.chatState.requiresComposerModeReview == review && vm.chatState.composerText == draft &&
                                vm.chatState.messages.size == 1 && vm.chatState.messages.singleOrNull()?.id == message.id &&
                                vm.chatState.messages.singleOrNull()?.content == chatText &&
                                vm.chatState.messages.singleOrNull()?.role == ChatRole.USER &&
                                vm.chatState.pendingAttachments.isEmpty() && vm.activeAgentJob == null &&
                                !vm.chatState.isStreaming && !vm.chatState.isModelLoading && !vm.agentModelWork.hasOutstandingWork() &&
                                !vm.uiState.showPermissionsHub && !vm.uiState.showEngineSwitcherSheet &&
                                !vm.chatState.showParametersSheet && vm.uiState.activeTakeOverPrompt == null &&
                                (if (running) vm.activeEngine === engine && vm.uiState.isRunning && vm.uiState.runningSessionId == sessionId
                                else vm.activeEngine == null && !vm.uiState.isRunning && vm.uiState.runningSessionId == null)
                        }
                        return ok && TaskStateStore.load(ctx) == null
                    }
                    val rootDeadline = SystemClock.uptimeMillis() + 5_000
                    var initialWindow: ActiveWindow? = null
                    while (initialWindow == null && SystemClock.uptimeMillis() < rootDeadline) {
                        assertOffline(inst)
                        initialWindow = snapshot(inst)
                        if (initialWindow == null) SystemClock.sleep(100)
                    }
                    val rootId = checkNotNull(initialWindow) { "Missing initial owned window" }.id
                    val minTouch = minimumTouchPx(inst)
                    val configuredImePackage = android.provider.Settings.Secure.getString(
                        ctx.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
                    )?.let { android.content.ComponentName.unflattenFromString(it)?.packageName }
                    fun safeWindow(expectIme: Boolean): Boolean {
                        val windows = ui.windows
                        if (windows.isEmpty() || windows.size > 16 || windows.map { it.id }.distinct().size != windows.size) return false
                        val active = windows.singleOrNull { it.isActive &&
                            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.id == rootId && it.root?.packageName?.toString() == ctx.packageName } ?: return false
                        if (!active.isFocused) return false
                        var imeCount = 0
                        for (w in windows) {
                            if (w.id == active.id) continue
                            val pkg = w.root?.packageName?.toString()
                            when {
                                expectIme && w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                                    !configuredImePackage.isNullOrBlank() && pkg == configuredImePackage && !w.isActive -> imeCount++
                                !w.isActive && !w.isFocused && w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                                    pkg in setOf("android", "com.android.systemui") -> Unit
                                else -> return false
                            }
                        }
                        return imeCount == if (expectIme) 1 else 0
                    }
                    fun owned(tab: AgentTab, review: Boolean, ime: Boolean = false, running: Boolean = true): ActiveWindow? {
                        assertOffline(inst)
                        if (!matches(tab, review, running) || (keyboardTop(inst, activity) != null) != ime || !safeWindow(ime)) return null
                        return snapshot(inst)?.takeIf { it.id == rootId && it.packageName == ctx.packageName }
                    }
                    fun fullRect(window: ActiveWindow, label: String): Rect? {
                        val node = select(window, { exact(it, label) }, true) ?: return null
                        val rect = bounds(node)
                        return rect.takeIf { window.area.contains(it) && it.width() >= minTouch && it.height() >= minTouch }
                    }
                    fun stopRect(window: ActiveWindow): Rect? {
                        val labels = window.captured.filter { it.visible && window.area.agentCapturedBounds().contains(it.area) &&
                            (it.text == stopLabel || it.description == stopLabel) }.map { it.area }.distinct()
                        if (labels.size != 1) return null
                        return fullRect(window, stopLabel)
                    }
                    fun awaitStop(tab: AgentTab, review: Boolean, ime: Boolean = false,
                                   accept: (ActiveWindow, Rect) -> Boolean = { _, _ -> true }): Rect {
                        val deadline = SystemClock.uptimeMillis() + 8_000
                        var previous: Rect? = null
                        while (SystemClock.uptimeMillis() < deadline) {
                            val w = owned(tab, review, ime)
                            val rect = w?.let { stopRect(it) }
                            if (w != null && rect != null && accept(w, rect)) {
                                if (rect == previous) return rect
                                previous = rect
                            } else previous = null
                            SystemClock.sleep(120)
                        }
                        error("Canonical Stop placement not proven: tab=$tab ime=$ime")
                    }
                    fun tapOwned(tab: AgentTab, review: Boolean, match: (AccessibilityNodeInfo) -> Boolean,
                                 actionable: Boolean = true, required: Rect? = null) {
                        val w = checkNotNull(owned(tab, review)) { "Unsafe window before fixture tap" }
                        val node = checkNotNull(select(w, match, actionable)) { "Exact fixture target not available" }
                        val rect = bounds(node)
                        check(w.area.contains(rect) && !rect.isEmpty && (!actionable ||
                            (rect.width() >= minTouch && rect.height() >= minTouch)))
                        check(required == null || rect == required)
                        check(matches(tab, review) && keyboardTop(inst, activity) == null && safeWindow(false))
                        val active = checkNotNull(ui.rootInActiveWindow)
                        check(active.windowId == rootId && active.packageName?.toString() == ctx.packageName &&
                            bounds(active) == w.area && bounds(node) == rect && node.windowId == rootId &&
                            node.packageName?.toString() == ctx.packageName && node.isVisibleToUser &&
                            (!actionable || (node.isClickable && node.isEnabled &&
                                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })))
                        tap(inst, node, sync = false)
                    }
                    fun awaitState(tab: AgentTab, review: Boolean, running: Boolean = true) {
                        val deadline = SystemClock.uptimeMillis() + 12_000
                        while (SystemClock.uptimeMillis() < deadline) {
                            if (matches(tab, review, running)) return
                            SystemClock.sleep(100)
                        }
                        error("Exact fixture state not retained: tab=$tab running=$running")
                    }
                    fun nav(from: AgentTab, to: AgentTab, review: Boolean) {
                        val key = when (to) {
                            AgentTab.CHAT -> "chat"
                            AgentTab.AGENT -> "agent"
                            AgentTab.MODELS -> "models"
                            AgentTab.SETTINGS -> "settings"
                            else -> error("Unsupported fixture destination")
                        }
                        tapOwned(from, review, { it.viewIdResourceName == "silentexec_nav_$key" })
                        awaitState(to, true)
                    }
                    val globalStop = awaitStop(AgentTab.AGENT, false)
                    marker("AGENT_GLOBAL")
                    nav(AgentTab.AGENT, AgentTab.CHAT, false)
                    var modelLabel = ""
                    inst.runOnMainSync { modelLabel = vm.uiState.activeProviderLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" } }
                    val toolbarLabels = listOf(if (ar) "سجل المحادثات" else "Chat History", modelLabel,
                        if (ar) "المزيد من خيارات المحادثة" else "More chat options",
                        if (ar) "محادثة جديدة" else "New Chat")
                    fun inlineFull(w: ActiveWindow, stop: Rect): Boolean {
                        val targets = toolbarLabels.map { fullRect(w, it) ?: return false }
                        return stop != globalStop && targets.indices.none { i ->
                            (0 until i).any { j -> Rect.intersects(targets[i], targets[j]) }
                        } && targets.all { !Rect.intersects(it, stop) && stop.centerY() in it.top until it.bottom }
                    }
                    val inline = profile != "narrow"
                    val chatStop = awaitStop(AgentTab.CHAT, true) { w, stop ->
                        if (inline) inlineFull(w, stop) else stop == globalStop
                    }
                    marker(if (inline) "CHAT_INLINE_FULL_TOOLBAR" else "NARROW_CHAT_GLOBAL")
                    scalar("CHAT_STOP,${chatStop.left}:${chatStop.top}:${chatStop.right}:${chatStop.bottom},GLOBAL,${globalStop.left}:${globalStop.top}:${globalStop.right}:${globalStop.bottom},MIN,$minTouch")
                    if (scenario == "partial") {
                        // Actual held partial swipe, mirrored by locale. The path
                        // stays in the synthetic message's empty opposite gutter.
                        val w = checkNotNull(owned(AgentTab.CHAT, true))
                        check(stopRect(w) == chatStop)
                        fun messageArea(window: ActiveWindow): AgentCapturedBounds? =
                            window.captured.filter { it.visible && !it.area.empty &&
                                window.area.agentCapturedBounds().contains(it.area) &&
                                (it.text == chatText || it.description == chatText) }.map { it.area }.distinct().singleOrNull()
                        val expectedMessage = checkNotNull(messageArea(w)) { "Exact synthetic message gutter not proven" }
                        val mr = Rect(expectedMessage.left, expectedMessage.top, expectedMessage.right, expectedMessage.bottom)
                        val sx = if (ar) w.area.right - 2 * minTouch else w.area.left + 2 * minTouch
                        val ex = sx + (if (ar) -1 else 1) * minTouch * 3 / 2
                        val y = mr.centerY()
                        val guardHalfHeight = maxOf(1, minTouch / 4)
                        val sweep = Rect(minOf(sx, ex), y - guardHalfHeight, maxOf(sx, ex) + 1, y + guardHalfHeight + 1)
                        val immutableSweep = sweep.agentCapturedBounds()
                        fun sweepIsSafe(sample: ActiveWindow): Boolean {
                            if (sample.id != rootId || sample.packageName != ctx.packageName ||
                                sample.area != w.area || !sample.area.contains(sweep) || messageArea(sample) != expectedMessage ||
                                !(if (ar) ex > mr.right + minTouch else ex < mr.left - minTouch) ||
                                sample.nodes.size != sample.captured.size) return false
                            // All visible intersecting nodes count, including
                            // partially clipped or out-of-root action targets.
                            return sample.nodes.indices.none { i ->
                                val node = sample.nodes[i]
                                val captured = sample.captured[i]
                                captured.visible && !captured.area.empty && captured.area.intersects(immutableSweep) &&
                                    (node.isClickable || node.isLongClickable || node.isEditable ||
                                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK ||
                                            it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
                            }
                        }
                        fun gestureOwner(): Boolean {
                            if (!matches(AgentTab.CHAT, true) || keyboardTop(inst, activity) != null || !safeWindow(false)) return false
                            val active = ui.rootInActiveWindow ?: return false
                            return active.windowId == rootId && active.packageName?.toString() == ctx.packageName &&
                                bounds(active) == w.area
                        }
                        check(sweepIsSafe(w))
                        val start = SystemClock.uptimeMillis()
                        fun motion(kind: Int, x: Int): Boolean {
                            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), kind, x.toFloat(), y.toFloat(), 0)
                            return try {
                                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                                ui.injectInputEvent(event, true)
                            } finally { event.recycle() }
                        }
                        var held = false
                        var moved = false
                        var partialWidth = 0
                        var maxPaneCount = 0
                        var maxClippedWidth = 0
                        var globalSamples = 0
                        try {
                            // Reacquire the immutable same message and sweep
                            // immediately before the single guarded DOWN.
                            val fresh = checkNotNull(owned(AgentTab.CHAT, true))
                            check(sweepIsSafe(fresh) && stopRect(fresh) == chatStop && gestureOwner())
                            check(motion(MotionEvent.ACTION_DOWN, sx))
                            held = true
                            SystemClock.sleep(70)
                            check(gestureOwner())
                            check(motion(MotionEvent.ACTION_MOVE, sx + (ex - sx) / 2))
                            moved = true
                            SystemClock.sleep(70)
                            check(gestureOwner())
                            check(motion(MotionEvent.ACTION_MOVE, ex))
                            val deadline = SystemClock.uptimeMillis() + 1_800
                            var previous: Rect? = null
                            val sheetPx = kotlin.math.round(304f * activity.resources.displayMetrics.density).toInt()
                            while (SystemClock.uptimeMillis() < deadline) {
                                val sample = owned(AgentTab.CHAT, true)
                                val panes = sample?.nodes?.filter { n ->
                                    n.isVisibleToUser && android.os.Build.VERSION.SDK_INT >= 28 &&
                                        !n.paneTitle.isNullOrBlank()
                                }.orEmpty()
                                maxPaneCount = maxOf(maxPaneCount, panes.size)
                                val pane = panes.singleOrNull()
                                val clipped = if (sample != null && pane != null) Rect(bounds(pane)).takeIf { it.intersect(sample.area) } else null
                                maxClippedWidth = maxOf(maxClippedWidth, clipped?.width() ?: 0)
                                val actualPartial = sample != null && clipped != null && clipped.width() in 1 until sheetPx &&
                                    (if (ar) clipped.right == sample.area.right else clipped.left == sample.area.left)
                                val globalSeen = sample != null && stopRect(sample) == globalStop
                                if (globalSeen) globalSamples++
                                if (actualPartial && globalSeen) {
                                    if (clipped == previous) {
                                        partialWidth = clipped!!.width()
                                        break
                                    }
                                    previous = clipped
                                } else previous = null
                                SystemClock.sleep(100)
                            }
                            if (partialWidth > 0) {
                                SystemClock.sleep(300)
                                check(gestureOwner())
                                check(motion(MotionEvent.ACTION_MOVE, ex))
                                SystemClock.sleep(100)
                                check(gestureOwner())
                                check(motion(MotionEvent.ACTION_UP, ex))
                                held = false
                            }
                        } finally {
                            if (held) check(motion(MotionEvent.ACTION_CANCEL, if (moved) ex else sx))
                        }
                        scalar("PARTIAL_OBSERVATIONS,$maxPaneCount,$maxClippedWidth,$globalSamples")
                        check(partialWidth > 0) { "Actual partial drawer pane and global Stop not jointly proven" }
                        val reclosed = awaitStop(AgentTab.CHAT, true) { win, r -> r == chatStop && inlineFull(win, r) }
                        check(reclosed == chatStop)
                        scalar("PARTIAL_WIDTH,$partialWidth,DIRECTION,${if (ar) "RTL" else "LTR"}")
                        marker("PARTIAL_GLOBAL_THEN_RECLOSED_INLINE")
                    }
                    if (scenario == "ime_fallback" || scenario == "ime_diagnostic" || scenario == "ime_relocation") {
                        // Distinct narrow/large-text running review: prove reachable
                        // controls at individually visible positions, never claim
                        // that the entire lower panel fits at once.
                        val warning = if (ar) "اختر وجهة المسودة قبل الإرسال. لم يتغير نصها."
                            else "Choose a destination for this draft before sending. Its text is unchanged."
                        val labels = if (ar) listOf("اختيار المحادثة للمسودة المستعادة", "اختيار الوكيل للمسودة المستعادة",
                            "إرفاق ملف أو صورة", "التبديل إلى وضع الوكيل", "إدخال صوتي", "إيقاف")
                            else listOf("Choose Chat for restored draft", "Choose Agent for restored draft",
                            "Attach file or image", "Switch to Agent mode", "Voice input", "Stop")
                        fun rectCode(r: Rect?) = r?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE"
                        fun bit(value: Boolean) = if (value) 1 else 0
                        fun sameNode(w: ActiveWindow, index: Int): Boolean {
                            if (w.nodes.size != w.captured.size || index !in w.captured.indices) return false
                            val e = w.captured[index]
                            val n = w.nodes[index]
                            return e.windowId == rootId && e.packageName == ctx.packageName && e.visible &&
                                n.windowId == rootId && n.packageName?.toString() == ctx.packageName && n.isVisibleToUser &&
                                !e.area.empty && bounds(n).agentCapturedBounds() == e.area
                        }
                        fun panelIndex(w: ActiveWindow): Int? {
                            val i = w.captured.indices.filter {
                                w.captured[it].viewId == "silentexec_compact_review_composer_scroll" && sameNode(w, it)
                            }.singleOrNull() ?: return null
                            val n = w.nodes[i]
                            return i.takeIf { n.viewIdResourceName == "silentexec_compact_review_composer_scroll" &&
                                n.isEnabled && n.isScrollable && w.area.contains(bounds(n)) }
                        }
                        fun descendant(w: ActiveWindow, child: Int, panel: Int): Boolean {
                            var i = child
                            while (i in w.captured.indices && i > panel) {
                                val p = w.captured[i].parentIndex
                                if (p !in 0 until i) return false
                                if (p == panel) return true
                                i = p
                            }
                            return false
                        }
                        fun field(w: ActiveWindow, requireFocus: Boolean): AccessibilityNodeInfo? =
                            w.nodes.indices.filter { i ->
                                val n = w.nodes[i]
                                sameNode(w, i) && n.isEditable && n.isEnabled && n.text?.toString() == draft &&
                                    (!requireFocus || n.isFocused)
                            }.singleOrNull()?.let { w.nodes[it] }
                        fun anchorRects(w: ActiveWindow): List<Rect?> {
                            val panel = panelIndex(w) ?: return List(8) { null }
                            val panelRect = bounds(w.nodes[panel])
                            val predicates = listOf<(AccessibilityNodeInfo)->Boolean>(
                                { it.isEditable && it.text?.toString() == draft },
                                { exact(it, warning) }
                            ) + labels.map { label -> { node: AccessibilityNodeInfo -> exact(node, label) } }
                            return predicates.map { predicate ->
                                val areas = w.nodes.indices.filter { i -> sameNode(w, i) && descendant(w, i, panel) &&
                                    panelRect.contains(bounds(w.nodes[i])) && predicate(w.nodes[i])
                                }.map { i -> bounds(w.nodes[i]) }.distinct()
                                areas.singleOrNull()
                            }
                        }
                        data class MovementWitness(val anchor: Int, val a: Rect, val b: Rect)
                        // Exact owned touch gesture in an empty side gutter of the
                        // review panel. Never swipe through even clipped action
                        // targets or the editable field; recheck before every
                        // input event and cancel a held stream on any failure.
                        fun guardedDrag(phase: String, forward: Boolean, pinnedPanel: Rect,
                                        owner: () -> ActiveWindow?): MovementWitness {
                            val initial = checkNotNull(owner()) { "No owned panel before narrow drag" }
                            val initialTop = keyboardTop(inst, activity)
                            val initialPanel = checkNotNull(panelIndex(initial))
                            val initialNode = initial.nodes[initialPanel]
                            check(bounds(initialNode) == pinnedPanel)
                            val directionAction = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                            check(initialNode.actionList.any { it.id == directionAction })
                            val step = minOf(32, (pinnedPanel.height() - 12) / 2)
                            check(step >= 16) { "Narrow panel too short for safe drag" }
                            val middle = pinnedPanel.centerY()
                            val sy = if (forward) middle + step / 2 else middle - step / 2
                            val ey = if (forward) sy - step else sy + step
                            fun safeSweep(w: ActiveWindow, sweep: Rect): Boolean {
                                val panel = panelIndex(w) ?: return false
                                if (w.id != rootId || w.packageName != ctx.packageName || w.area != initial.area ||
                                    bounds(w.nodes[panel]) != pinnedPanel || !pinnedPanel.contains(sweep) ||
                                    w.nodes.size != w.captured.size) return false
                                val rootNow = ui.rootInActiveWindow ?: return false
                                if (rootNow.windowId != rootId || rootNow.packageName?.toString() != ctx.packageName ||
                                    bounds(rootNow) != initial.area || keyboardTop(inst, activity) != initialTop ||
                                    !safeWindow(initialTop != null) || !matches(AgentTab.CHAT, true)) return false
                                val capturedSweep = sweep.agentCapturedBounds()
                                val clear = w.nodes.indices.none { i ->
                                    val n = w.nodes[i]
                                    val e = w.captured[i]
                                    // Include clipped and out-of-parent visible
                                    // actions, and nested scrollable controls.
                                    val dangerous = n.isClickable || n.isLongClickable || n.isEditable ||
                                        (i != panel && n.isScrollable) || n.actionList.any {
                                            it.id == AccessibilityNodeInfo.ACTION_CLICK || it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
                                        }
                                    dangerous && ((e.visible && !e.area.empty && e.area.intersects(capturedSweep)) ||
                                        (n.isVisibleToUser && !bounds(n).isEmpty && Rect.intersects(bounds(n), sweep)))
                                }
                                if (!clear || keyboardTop(inst, activity) != initialTop ||
                                    !safeWindow(initialTop != null) || !matches(AgentTab.CHAT, true)) return false
                                val lastRoot = ui.rootInActiveWindow ?: return false
                                return lastRoot.windowId == rootId && lastRoot.packageName?.toString() == ctx.packageName &&
                                    bounds(lastRoot) == initial.area
                            }
                            val x = listOf(pinnedPanel.left + 8, pinnedPanel.right - 8,
                                pinnedPanel.left + 10, pinnedPanel.right - 10).distinct().firstOrNull { candidate ->
                                safeSweep(initial, Rect(candidate - 2, minOf(sy, ey) - 2, candidate + 3, maxOf(sy, ey) + 3))
                            } ?: error("No empty owned review-panel drag gutter")
                            val sweep = Rect(x - 2, minOf(sy, ey) - 2, x + 3, maxOf(sy, ey) + 3)
                            val initialAnchors = anchorRects(initial)
                            var previous = initialAnchors
                            var witness: MovementWitness? = null
                            val direction = if (forward) -1 else 1
                            fun observeMovement(w: ActiveWindow) {
                                val now = anchorRects(w)
                                previous.zip(now).forEachIndexed { index, (a, b) ->
                                    if (a != null && b != null && a.width() == b.width() && a.height() == b.height() &&
                                        a.left == b.left && a.right == b.right) {
                                        val delta = (b.top - a.top) * direction
                                        check(delta >= 0) { "Narrow drag moved a common anchor in the opposite direction" }
                                        if (delta > 0 && witness == null) witness = MovementWitness(index, Rect(a), Rect(b))
                                    }
                                }
                                previous = now
                            }
                            val downTime = SystemClock.uptimeMillis()
                            fun motion(kind: Int, y: Int): Boolean {
                                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), kind, x.toFloat(), y.toFloat(), 0)
                                return try {
                                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                                    ui.injectInputEvent(event, true)
                                } finally { event.recycle() }
                            }
                            fun fresh(): ActiveWindow = checkNotNull(owner()).also {
                                check(safeSweep(it, sweep)) { "Narrow drag owner/gutter changed; no further movement" }
                            }
                            fun dispatchReady(requireDirection: Boolean = false): Boolean {
                                val latest = fresh()
                                if (requireDirection) {
                                    val n = latest.nodes[checkNotNull(panelIndex(latest))]
                                    if (n.actionList.none { it.id == directionAction }) return false
                                }
                                // Last guard follows all anchor/action metadata
                                // reads. No observation/telemetry before input.
                                return safeSweep(latest, sweep)
                            }
                            var held = false
                            var lastY = sy
                            var directionAdvertised = false
                            try {
                                val beforeDown = fresh()
                                check(anchorRects(beforeDown) == previous) { "Narrow drag anchors changed before DOWN" }
                                directionAdvertised = dispatchReady(requireDirection = true)
                                check(directionAdvertised)
                                // Treat an attempted DOWN as a held stream until
                                // a successful UP; uncertain injection gets one CANCEL.
                                held = true
                                check(motion(MotionEvent.ACTION_DOWN, sy))
                                for (part in 1..4) {
                                    SystemClock.sleep(75)
                                    val beforeMove = fresh()
                                    if (part == 1) check(anchorRects(beforeMove) == previous) { "Narrow drag anchors changed before MOVE" }
                                    else observeMovement(beforeMove)
                                    val y = sy + (ey - sy) * part / 4
                                    check(dispatchReady())
                                    check(motion(MotionEvent.ACTION_MOVE, y))
                                    lastY = y
                                }
                                // End velocity is deliberately low; do not fling
                                // through unknown positions or adjacent controls.
                                SystemClock.sleep(180)
                                observeMovement(fresh())
                                check(dispatchReady())
                                check(motion(MotionEvent.ACTION_UP, ey))
                                held = false
                                SystemClock.sleep(120)
                                observeMovement(fresh())
                            } finally {
                                if (held) check(motion(MotionEvent.ACTION_CANCEL, lastY))
                            }
                            val proof = checkNotNull(witness) { "No common actual narrow drag displacement" }
                            check(previous != initialAnchors) { "Narrow drag returned to unchanged geometry; no further input" }
                            scalar("FALLBACK_DRAG,$phase,${rectCode(initial.area)},${rectCode(pinnedPanel)},${rectCode(sweep)}," +
                                "${if (forward) "FORWARD" else "BACKWARD"},$sy,$ey,${proof.anchor},${rectCode(proof.a)},${rectCode(proof.b)},${bit(directionAdvertised)}," +
                                initialAnchors.joinToString("|") { rectCode(it) } + "," +
                                previous.joinToString("|") { rectCode(it) })
                            return proof
                        }
                        val preRoot = checkNotNull(owned(AgentTab.CHAT, true))
                        fun preWindow(): ActiveWindow? = owned(AgentTab.CHAT, true)?.takeIf {
                            it.area == preRoot.area && stopRect(it) == chatStop
                        }
                        fun fullPreField(w: ActiveWindow): AccessibilityNodeInfo? = field(w, false)?.takeIf { n ->
                            val rect = bounds(n)
                            w.area.contains(rect) && rect.width() >= minTouch && rect.height() >= minTouch
                        }
                        var preCandidate = preRoot
                        var preField = fullPreField(preCandidate)
                        if (preField == null) {
                            val p = checkNotNull(panelIndex(preCandidate)) { "Initial draft field and review scroll panel not proven" }
                            val prePanel = bounds(preCandidate.nodes[p])
                            for (attempt in 1..12) {
                                if (preField != null) break
                                val current = checkNotNull(preWindow())
                                val i = checkNotNull(panelIndex(current))
                                check(bounds(current.nodes[i]) == prePanel &&
                                    current.nodes[i].actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD })
                                val priorAnchors = anchorRects(current)
                                guardedDrag("PRE_FORWARD_$attempt", true, prePanel) { preWindow() }
                                marker("FALLBACK_GESTURE_PRE_FORWARD_$attempt")
                                preCandidate = checkNotNull(preWindow())
                                preField = fullPreField(preCandidate)
                                check(preField != null || anchorRects(preCandidate) != priorAnchors) {
                                    "Narrow pre-focus drag no longer exposes different geometry; no further input"
                                }
                            }
                        }
                        val before = checkNotNull(preWindow())
                        val beforeField = checkNotNull(fullPreField(before)) { "Initial narrow draft field not proven after bounded owned reach" }
                        val beforeRect = bounds(beforeField)
                        check(before.area.contains(beforeRect) && beforeRect.width() >= minTouch && beforeRect.height() >= minTouch &&
                            stopRect(before) == chatStop)
                        scalar("FALLBACK_PRE_FIELD,${rectCode(beforeRect)}")
                        val focus = checkNotNull(owned(AgentTab.CHAT, true))
                        val exactField = checkNotNull(field(focus, false))
                        val active = checkNotNull(ui.rootInActiveWindow)
                        check(focus.area == before.area && bounds(exactField) == beforeRect &&
                            active.windowId == rootId && active.packageName?.toString() == ctx.packageName &&
                            bounds(active) == before.area && exactField.windowId == rootId &&
                            exactField.packageName?.toString() == ctx.packageName && exactField.isVisibleToUser &&
                            exactField.isEnabled && exactField.isFocusable && !exactField.isFocused &&
                            exactField.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS } &&
                            matches(AgentTab.CHAT, true) && keyboardTop(inst, activity) == null && safeWindow(false))
                        check(exactField.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
                        marker("FALLBACK_EXACT_SEMANTIC_FOCUS")
                        val imeDeadline = SystemClock.uptimeMillis() + 8_000
                        // Diagnostic only: wait passively for the trusted keyboard's actual
                        // bounds and the app's inset to converge. Unknown/foreign ownership
                        // is terminal; no input is sent during the transition.
                        fun transitionIme(): Pair<Int, Rect>? {
                            assertOffline(inst)
                            check(matches(AgentTab.CHAT, true))
                            val windows = ui.windows
                            check(windows.isNotEmpty() && windows.size <= 16 &&
                                windows.map { it.id }.distinct().size == windows.size)
                            val activeWindow = windows.singleOrNull { it.isActive && it.isFocused &&
                                it.id == rootId && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                                it.root?.packageName?.toString() == ctx.packageName }
                                ?: error("Diagnostic transition owner not proven")
                            var ime: Rect? = null
                            for (window in windows) {
                                if (window.id == activeWindow.id) continue
                                val pkg = window.root?.packageName?.toString()
                                when {
                                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                                        !configuredImePackage.isNullOrBlank() && pkg == configuredImePackage &&
                                        !window.isActive && !window.isFocused && ime == null ->
                                        ime = Rect().also(window::getBoundsInScreen)
                                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                                        !window.isActive && !window.isFocused &&
                                        pkg in setOf("android", "com.android.systemui") -> Unit
                                    else -> error("Diagnostic transition unknown window; no further input")
                                }
                            }
                            val root = checkNotNull(ui.rootInActiveWindow)
                            check(root.windowId == rootId && root.packageName?.toString() == ctx.packageName &&
                                matches(AgentTab.CHAT, true))
                            val y = keyboardTop(inst, activity)
                            val actualIme = ime
                            if (y == null || actualIme == null || bounds(root) != before.area ||
                                actualIme.isEmpty || !Rect.intersects(actualIme, before.area) ||
                                kotlin.math.abs(actualIme.top - y) > 1) return null
                            check(safeWindow(true)) { "Diagnostic transition ownership not stable; no further input" }
                            return y to actualIme
                        }
                        val top = if (scenario == "ime_diagnostic" || scenario == "ime_relocation") {
                            check(scenario != "ime_diagnostic" || (ar && profile == "narrow"))
                            var previous: Pair<Int, Rect>? = null
                            var stable: Pair<Int, Rect>? = null
                            while (SystemClock.uptimeMillis() < imeDeadline) {
                                val current = transitionIme()
                                if (current != null && current == previous) {
                                    stable = current
                                    break
                                }
                                previous = current
                                SystemClock.sleep(120)
                            }
                            val accepted = checkNotNull(stable) { "Diagnostic stable IME not proven" }
                            scalar("DIAGNOSTIC_IME_STABLE,${accepted.first},${rectCode(accepted.second)}")
                            accepted.first
                        } else {
                            while (keyboardTop(inst, activity) == null && SystemClock.uptimeMillis() < imeDeadline) {
                                assertOffline(inst)
                                SystemClock.sleep(100)
                            }
                            checkNotNull(keyboardTop(inst, activity)) { "Narrow IME not observed" }
                        }
                        var panelPin: Rect? = null
                        fun ownedPanel(): ActiveWindow? {
                            val w = owned(AgentTab.CHAT, true, ime = true) ?: return null
                            val index = panelIndex(w) ?: return null
                            val panel = bounds(w.nodes[index])
                            return w.takeIf { w.area == before.area && keyboardTop(inst, activity) == top &&
                                stopRect(w) == globalStop && globalStop.bottom <= top &&
                                panel.top >= globalStop.bottom && panel.bottom <= top &&
                                (panelPin == null || panel == panelPin) &&
                                w.nodes.none { it.isVisibleToUser && !bounds(it).isEmpty && it.viewIdResourceName == "silentexec_nav_agent" } }
                        }
                        if (scenario == "ime_relocation") {
                            // Independent focused-field geometry only. Do not
                            // claim warning coverage, review choice behavior,
                            // task completion, Back, or Stop retirement here.
                            data class FieldSample(
                                val panel: Rect, val field: Rect?, val full: Boolean,
                                val anchors: List<Rect?>, val forward: Boolean, val backward: Boolean
                            )
                            fun sameOwner(): Boolean {
                                val root = ui.rootInActiveWindow ?: return false
                                return matches(AgentTab.CHAT, true) && safeWindow(true) &&
                                    keyboardTop(inst, activity) == top && root.windowId == rootId &&
                                    root.packageName?.toString() == ctx.packageName && bounds(root) == before.area
                            }
                            fun readField(): FieldSample? {
                                check(sameOwner()) { "Relocation owner changed; no further input" }
                                val w = ownedPanel()
                                if (w == null) {
                                    check(sameOwner()) { "Relocation panel owner changed; no further input" }
                                    return null
                                }
                                val panelIndex = checkNotNull(panelIndex(w))
                                val panelNode = w.nodes[panelIndex]
                                val panel = bounds(panelNode)
                                val editable = field(w, true)
                                val r = editable?.let {
                                    val index = w.nodes.indexOfFirst { n -> n === it }
                                    check(index >= 0 && sameNode(w, index) && descendant(w, index, panelIndex))
                                    bounds(it).takeIf { b -> !b.isEmpty }
                                }
                                val full = r != null && panel.contains(r) && r.width() >= minTouch &&
                                    r.height() >= minTouch && r.bottom <= top && !Rect.intersects(r, globalStop)
                                val anchors = anchorRects(w)
                                val forward = panelNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                                val backward = panelNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
                                check(sameOwner()) { "Relocation snapshot owner changed; no further input" }
                                return FieldSample(panel, r, full, anchors, forward, backward)
                            }
                            fun awaitField(fullRequired: Boolean, differentFrom: FieldSample? = null): FieldSample {
                                val deadline = SystemClock.uptimeMillis() + 5_000
                                var previous: FieldSample? = null
                                while (SystemClock.uptimeMillis() < deadline) {
                                    val value = readField()
                                    val eligible = value != null && (!fullRequired || value.full) &&
                                        (differentFrom == null || (value.anchors != differentFrom.anchors &&
                                            value.field != differentFrom.field))
                                    if (eligible && value == previous) return checkNotNull(value)
                                    previous = if (eligible) value else null
                                    SystemClock.sleep(120)
                                }
                                error("Focused review field geometry not proven; no further input")
                            }
                            fun recordField(phase: String, value: FieldSample) {
                                scalar("RELOCATION_FIELD,$phase,${rectCode(before.area)},${rectCode(globalStop)},$top," +
                                    "${rectCode(value.panel)},${rectCode(value.field)},${bit(value.full)}," +
                                    "${bit(value.forward)},${bit(value.backward)}," +
                                    value.anchors.joinToString("|") { rectCode(it) })
                            }
                            val initial = awaitField(true)
                            panelPin = Rect(initial.panel)
                            check(awaitField(true) == initial && sameOwner())
                            recordField("INITIAL", initial)
                            marker("RELOCATION_FOCUSED_FULL48")
                            // One actual bounded owned gutter displacement,
                            // then observe without input for longer than the
                            // source's bounded relocation request. No equivalent
                            // retry and no assumption of movement from scroll flags.
                            if (initial.forward || initial.backward) {
                                val forward = initial.forward
                                check(awaitField(true) == initial && sameOwner())
                                guardedDrag("RELOCATION_AWAY", forward, initial.panel) { ownedPanel() }
                                marker("RELOCATION_ACTUAL_USER_SCROLL")
                                val moved = awaitField(false, initial)
                                check(moved.panel == initial.panel)
                                recordField("MOVED", moved)
                                val settleStart = SystemClock.uptimeMillis()
                                val settleDeadline = settleStart + 3_600
                                var observed = 0
                                while (SystemClock.uptimeMillis() < settleDeadline) {
                                    check(readField() == moved && sameOwner()) {
                                        "Review editor position reset after user scroll; no further input"
                                    }
                                    observed++
                                    SystemClock.sleep(120)
                                }
                                check(readField() == moved && sameOwner()) {
                                    "Review editor reset at final passive sample; no further input"
                                }
                                observed++
                                val elapsed = SystemClock.uptimeMillis() - settleStart
                                check(elapsed >= 3_600 && observed >= 3)
                                scalar("RELOCATION_PASSIVE_STABILITY,$elapsed,$observed")
                                recordField("SETTLED", moved)
                                marker("RELOCATION_NO_SCROLL_PIN")
                            } else {
                                marker("RELOCATION_SCROLL_RANGE_ABSENT")
                            }
                            check(sameOwner() && matches(AgentTab.CHAT, true))
                            marker("RELOCATION_OBSERVED_NO_FURTHER_INPUT")
                            return@withFixtureLocale
                        }
                        data class ControlNode(val depth: Int, val rect: Rect, val owned: Boolean, val visible: Boolean,
                                               val enabled: Boolean, val clickable: Boolean, val advertised: Boolean,
                                               val role: Boolean, val state: Boolean, val descendant: Boolean, val same: Boolean)
                        data class ControlProof(val chain: List<ControlNode>) {
                            val label get() = chain.first()
                            val target get() = chain.last()
                        }
                        fun code(node: ControlNode): String =
                            "${node.depth}:${bit(node.owned)}:${bit(node.visible)}:${bit(node.enabled)}:" +
                                "${bit(node.clickable)}:${bit(node.advertised)}:${bit(node.role)}:${bit(node.state)}:" +
                                "${bit(node.descendant)}:${bit(node.same)}:${rectCode(node.rect)}"
                        fun control(w: ActiveWindow, panel: Int, slot: Int): ControlProof? {
                            val label = labels[slot]
                            val labelIndex = w.captured.indices.filter { i ->
                                sameNode(w, i) && (w.captured[i].text == label || w.captured[i].description == label)
                            }.singleOrNull() ?: return null
                            if (!exact(w.nodes[labelIndex], label)) return null
                            val r = bounds(w.nodes[labelIndex])
                            if (r.width() < minTouch || r.height() < minTouch ||
                                !bounds(w.nodes[panel]).contains(r) || Rect.intersects(globalStop, r)) return null
                            var i = labelIndex
                            val chain = mutableListOf<ControlNode>()
                            for (depth in 0..8) {
                                if (!sameNode(w, i) || !descendant(w, i, panel) || bounds(w.nodes[i]) != r) return null
                                val n = w.nodes[i]
                                if (!n.isEnabled) return null
                                val click = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                                val e = w.captured[i]
                                val proof = ControlNode(depth, bounds(n), e.windowId == rootId && e.packageName == ctx.packageName &&
                                    n.windowId == rootId && n.packageName?.toString() == ctx.packageName,
                                    e.visible && n.isVisibleToUser, n.isEnabled, n.isClickable, click,
                                    n.className?.toString() == "android.widget.Button",
                                    android.os.Build.VERSION.SDK_INT >= 30 &&
                                        n.stateDescription?.toString() == (if (ar) "محادثة" else "Chat"),
                                    descendant(w, i, panel), bounds(n).agentCapturedBounds() == e.area)
                                chain += proof
                                if (n.isClickable || click) {
                                    if (!n.isClickable || !click || ((slot <= 1 || slot == 3) && !proof.role)) return null
                                    if (slot == 3 && (depth != 0 || !proof.state)) return null
                                    return ControlProof(chain.toList())
                                }
                                // Only review-choice labels may resolve an exact
                                // immutable same-rectangle actionable Button ancestor.
                                if (slot >= 2) return null
                                val parent = e.parentIndex
                                if (parent !in 0 until i) return null
                                i = parent
                            }
                            return null
                        }
                        data class WarningProof(val rect: Rect?, val count: Int, val required: Int, val bands: String, val minBand: Int,
                                                val readable: Boolean)
                        val required = warning.indices.filter { !warning[it].isWhitespace() }
                        val minBand = kotlin.math.floor(android.util.TypedValue.applyDimension(
                            android.util.TypedValue.COMPLEX_UNIT_SP, 12f, activity.resources.displayMetrics
                        )).toInt().coerceAtLeast(1) - 1
                        var blockedWarningOwner = false
                        var diagnosticGlyphs = "MISSING"
                        fun warningProof(w: ActiveWindow, panel: Int): WarningProof {
                            diagnosticGlyphs = "MISSING"
                            fun absent() = WarningProof(null, 0, required.size, "NONE", minBand, false)
                            val i = w.captured.indices.filter { sameNode(w, it) && w.captured[it].text == warning &&
                                descendant(w, it, panel) }.singleOrNull() ?: return absent()
                            val n = w.nodes[i]
                            val r = bounds(n)
                            if (n.text?.toString() != warning || !bounds(w.nodes[panel]).contains(r) || r.bottom > top) return absent()
                            val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
                            if (key !in n.availableExtraData) return WarningProof(r, 0, required.size, "NONE", minBand, false)
                            val fresh = ownedPanel() ?: run {
                                blockedWarningOwner = true
                                return absent()
                            }
                            val p = panelIndex(fresh) ?: return absent()
                            if (bounds(fresh.nodes[p]) != bounds(w.nodes[panel])) {
                                blockedWarningOwner = true
                                return absent()
                            }
                            val index = fresh.captured.indices.filter { sameNode(fresh, it) && fresh.captured[it].text == warning &&
                                descendant(fresh, it, p) && bounds(fresh.nodes[it]) == r }.singleOrNull() ?: return absent()
                            val exact = fresh.nodes[index]
                            val args = Bundle().apply {
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, warning.length)
                            }
                            if (!safeWindow(true) || !matches(AgentTab.CHAT, true) || keyboardTop(inst, activity) != top) {
                                blockedWarningOwner = true
                                return absent()
                            }
                            if (exact.text?.toString() != warning || key !in exact.availableExtraData) return absent()
                            val values = try {
                                if (!exact.refreshWithExtraData(key, args)) null else exact.extras.getParcelableArray(key)
                            } catch (_: Exception) { null }
                            val after = ownedPanel() ?: run {
                                blockedWarningOwner = true
                                return absent()
                            }
                            val afterPanel = panelIndex(after) ?: return absent()
                            if (bounds(after.nodes[afterPanel]) != bounds(fresh.nodes[p])) {
                                blockedWarningOwner = true
                                return absent()
                            }
                            val same = after.captured.indices.filter { sameNode(after, it) && after.captured[it].text == warning &&
                                descendant(after, it, afterPanel) && bounds(after.nodes[it]) == r }.singleOrNull()
                            if (same == null || values == null || values.size != warning.length ||
                                bounds(exact) != r || exact.windowId != rootId || exact.packageName?.toString() != ctx.packageName ||
                                exact.text?.toString() != warning)
                                return WarningProof(r, 0, required.size, "NONE", minBand, false)
                            if (scenario == "ime_diagnostic") {
                                // Fixed category counts only; no individual glyph,
                                // coordinates, text, or arbitrary metadata exported.
                                val categories = IntArray(6)
                                for (idx in required) {
                                    val value = values[idx]
                                    val box = value as? android.graphics.RectF
                                    when {
                                        value == null -> categories[0]++
                                        box == null -> categories[1]++
                                        !box.left.isFinite() || !box.top.isFinite() ||
                                            !box.right.isFinite() || !box.bottom.isFinite() -> categories[2]++
                                        box.isEmpty -> categories[3]++
                                        box.left < r.left - 1f || box.top < r.top - 1f ||
                                            box.right > r.right + 1f || box.bottom > r.bottom + 1f ||
                                            box.bottom > top + 1f -> categories[4]++
                                        else -> categories[5]++
                                    }
                                }
                                diagnosticGlyphs = categories.joinToString(":")
                            }
                            val boxes = required.mapNotNull { idx ->
                                (values[idx] as? android.graphics.RectF)?.takeIf { b ->
                                    !b.isEmpty && b.left.isFinite() && b.top.isFinite() && b.right.isFinite() && b.bottom.isFinite() &&
                                        b.left >= r.left - 1f && b.top >= r.top - 1f && b.right <= r.right + 1f &&
                                        b.bottom <= r.bottom + 1f && b.bottom <= top + 1f
                                }
                            }
                            val bands = boxes.map { kotlin.math.round(it.top).toInt() to kotlin.math.round(it.bottom).toInt() }
                                .distinct().sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
                            val complete = boxes.size == required.size && bands.isNotEmpty() &&
                                bands.all { it.second - it.first >= minBand } &&
                                kotlin.math.abs(bands.first().first - r.top) <= 1 &&
                                kotlin.math.abs(bands.last().second - r.bottom) <= 1 &&
                                bands.zipWithNext().all { (a, b) -> kotlin.math.abs(a.second - b.first) <= 1 }
                            return WarningProof(r, boxes.size, required.size,
                                bands.joinToString("|") { "${it.first}:${it.second}" }.ifEmpty { "NONE" }, minBand, complete)
                        }
                        data class ReachSample(val panel: Rect, val field: Rect?, val warning: WarningProof,
                                               val controls: List<ControlProof?>, val forward: Boolean, val backward: Boolean)
                        fun sample(): ReachSample? {
                            val w = ownedPanel() ?: return null
                            val i = panelIndex(w) ?: return null
                            val n = w.nodes[i]
                            val panel = bounds(n)
                            val editable = field(w, true)?.let { f ->
                                val fieldIndex = w.nodes.indexOfFirst { it === f }
                                bounds(f).takeIf { fieldIndex >= 0 && descendant(w, fieldIndex, i) &&
                                    it.width() >= minTouch && it.height() >= minTouch && panel.contains(it) }
                            }
                            val proof = warningProof(w, i)
                            if (blockedWarningOwner) return null
                            val controls = labels.indices.map { control(w, i, it) }
                            val areas = listOfNotNull(editable, proof.rect.takeIf { proof.readable }) + controls.mapNotNull { it?.target?.rect }
                            if (areas.any { !panel.contains(it) } ||
                                areas.indices.any { j -> (0 until j).any { k -> Rect.intersects(areas[j], areas[k]) } }) return null
                            return ReachSample(panel, editable, proof, controls,
                                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD },
                                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD })
                        }
                        fun ownerDiagnostic(phase: String) {
                            assertOffline(inst)
                            val windows = ui.windows
                            val ok = windows.isNotEmpty() && windows.size <= 16 && windows.map { it.id }.distinct().size == windows.size
                            val inventory = if (!ok) "NONE" else windows.map { window ->
                                val pkg = window.root?.packageName?.toString()
                                val role = when {
                                    pkg.isNullOrBlank() -> "MISSING"
                                    pkg == ctx.packageName -> "OWN"
                                    pkg == configuredImePackage && !configuredImePackage.isNullOrBlank() -> "CONFIGURED_IME"
                                    pkg == "android" -> "ANDROID"
                                    pkg == "com.android.systemui" -> "SYSTEMUI"
                                    else -> "OTHER"
                                }
                                val type = when (window.type) {
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ACCESSIBILITY_OVERLAY"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "DIVIDER"
                                    else -> "OTHER_TYPE"
                                }
                                "$type:$role:${bit(window.isActive)}:${bit(window.isFocused)}:${rectCode(Rect().also(window::getBoundsInScreen))}"
                            }.sorted().joinToString("|")
                            scalar("FALLBACK_OWNER_DIAGNOSTIC,$phase,${keyboardTop(inst, activity) ?: -1}," +
                                "${bit(matches(AgentTab.CHAT, true))},${windows.size},${bit(ok)},$inventory")
                        }
                        fun awaitReach(): ReachSample {
                            val deadline = SystemClock.uptimeMillis() + 4_000
                            var previous: ReachSample? = null
                            while (SystemClock.uptimeMillis() < deadline) {
                                if (!safeWindow(true) || !matches(AgentTab.CHAT, true) || keyboardTop(inst, activity) != top) {
                                    ownerDiagnostic("IME_GATE")
                                    error("Narrow IME owner changed; no further input")
                                }
                                val current = sample()
                                if (blockedWarningOwner || (panelPin != null && current == null)) {
                                    ownerDiagnostic("PANEL_GATE")
                                    error("Narrow warning/panel owner changed; no further input")
                                }
                                if (current != null && current == previous) return current
                                previous = current
                                SystemClock.sleep(120)
                            }
                            error("Narrow panel stable geometry not proven")
                        }
                        val covered = BooleanArray(8)
                        fun record(phase: String, value: ReachSample) {
                            if (value.warning.readable) covered[0] = true
                            if (value.field != null) covered[1] = true
                            value.controls.forEachIndexed { index, proof -> if (proof != null) covered[index + 2] = true }
                            scalar("FALLBACK_REACH,$phase,${rectCode(before.area)},${rectCode(globalStop)},$top,${rectCode(value.panel)}," +
                                "${rectCode(value.field)},${rectCode(value.warning.rect)},${value.warning.count},${value.warning.required}," +
                                "${value.warning.bands},${value.warning.minBand},${bit(value.warning.readable)},${bit(value.forward)},${bit(value.backward)}," +
                                value.controls.joinToString(",") { rectCode(it?.target?.rect) } + "," +
                                value.controls.joinToString("|") { if (it == null) "NONE" else it.chain.joinToString("~") { node -> code(node) } })
                        }
                        fun drag(current: ReachSample, forward: Boolean, phase: String): ReachSample {
                            check(awaitReach() == current && (if (forward) current.forward else current.backward))
                            guardedDrag(phase, forward, current.panel) { ownedPanel() }
                            marker("FALLBACK_GESTURE_$phase")
                            val next = awaitReach()
                            check(next.panel == current.panel)
                            // The held gesture already proved actual common
                            // displacement in intermediate owned snapshots.
                            // Require no contradictory common endpoint motion.
                            fun positions(value: ReachSample): List<Rect?> =
                                listOf(value.field, value.warning.rect) + value.controls.map { it?.target?.rect }
                            val direction = if (forward) -1 else 1
                            val shifts = positions(current).zip(positions(next)).mapNotNull { (a, b) ->
                                if (a != null && b != null && a.width() == b.width() && a.height() == b.height() &&
                                    a.left == b.left && a.right == b.right) (b.top - a.top) * direction else null
                            }
                            check(shifts.none { it < 0 } && positions(current) != positions(next)) {
                                "Narrow stable endpoint geometry unchanged or opposite; no further input"
                            }
                            record(phase, next)
                            return next
                        }
                        var current = awaitReach()
                        check(current.field != null) { "Focused narrow field not full48 above IME" }
                        panelPin = Rect(current.panel)
                        record("INITIAL", current)
                        if (scenario == "ime_diagnostic") {
                            // Direct bounded route to the top, no repeat of the
                            // earlier forward/action-row/restore/Stop scenario.
                            for (attempt in 1..6) {
                                if (!current.backward) break
                                current = drag(current, false, "BACKWARD_$attempt")
                            }
                            check(!current.backward && awaitReach() == current)
                            val w = checkNotNull(ownedPanel())
                            val i = checkNotNull(panelIndex(w))
                            check(bounds(w.nodes[i]) == current.panel)
                            val proof = warningProof(w, i)
                            check(!blockedWarningOwner && proof == current.warning)
                            val glyphs = diagnosticGlyphs
                            check(glyphs != "MISSING")
                            val choiceScalars = (0..1).map { slot ->
                                val exactIndices = w.captured.indices.filter { j ->
                                    w.captured[j].text == labels[slot] || w.captured[j].description == labels[slot]
                                }
                                val index = exactIndices.singleOrNull()
                                val chain = mutableListOf<String>()
                                if (index != null) {
                                    var j: Int = index
                                    for (depth in 0..8) {
                                        if (j !in w.captured.indices || !descendant(w, j, i)) break
                                        val n = w.nodes[j]
                                        val e = w.captured[j]
                                        val r = bounds(n)
                                        val owned = e.windowId == rootId && e.packageName == ctx.packageName &&
                                            n.windowId == rootId && n.packageName?.toString() == ctx.packageName
                                        check(owned) { "Diagnostic choice owner changed" }
                                        chain += listOf(depth, bit(owned), bit(e.visible && n.isVisibleToUser),
                                            bit(n.isEnabled), bit(n.isClickable),
                                            bit(n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }),
                                            bit(n.className?.toString() == "android.widget.Button"),
                                            bit(descendant(w, j, i)), bit(r.agentCapturedBounds() == e.area),
                                            bit(r.width() >= minTouch && r.height() >= minTouch &&
                                                current.panel.contains(r)), rectCode(r)).joinToString(":")
                                        val parent = e.parentIndex
                                        if (parent !in 0 until j || parent == i) break
                                        j = parent
                                    }
                                }
                                "${exactIndices.size};${chain.joinToString("~").ifEmpty { "NONE" }}"
                            }
                            val after = checkNotNull(ownedPanel())
                            check(after.area == w.area && bounds(after.nodes[checkNotNull(panelIndex(after))]) == current.panel &&
                                safeWindow(true) && matches(AgentTab.CHAT, true) && keyboardTop(inst, activity) == top)
                            scalar("DIAGNOSTIC_REVIEW_TOP,${rectCode(current.panel)},${rectCode(proof.rect)},${proof.required}," +
                                "$glyphs,${bit(proof.readable)},${choiceScalars.joinToString("|")}")
                            marker("DIAGNOSTIC_REVIEW_OBSERVED_NO_FURTHER_INPUT")
                            return@withFixtureLocale
                        }
                        // Each additional short gesture must independently
                        // prove actual common movement; no unchanged retries.
                        for (attempt in 1..12) {
                            if (covered.slice(4..7).all { it }) break
                            check(current.forward) { "End reached before full action row coverage" }
                            current = drag(current, true, "FORWARD_$attempt")
                        }
                        check(covered.slice(4..7).all { it })
                        for (attempt in 1..12) {
                            if (covered.slice(0..3).all { it }) break
                            check(current.backward) { "Start reached before full review coverage" }
                            current = drag(current, false, "BACKWARD_$attempt")
                        }
                        check(covered.slice(0..3).all { it })
                        for (attempt in 1..12) {
                            if (current.field != null) break
                            check(current.forward) { "End reached before full focused field restored" }
                            current = drag(current, true, "RESTORE_FORWARD_$attempt")
                        }
                        check(covered.all { it } && current.field != null) { "Not every narrow review/composer control reached fully" }
                        marker("FALLBACK_ALL_CONTROLS_REACHABLE_FIELD_RESTORED")
                        check(awaitReach() == current)
                        val finalWindow = checkNotNull(ownedPanel())
                        val finalField = checkNotNull(field(finalWindow, true))
                        val finalRoot = checkNotNull(ui.rootInActiveWindow)
                        check(descendant(finalWindow, finalWindow.nodes.indexOfFirst { it === finalField },
                            checkNotNull(panelIndex(finalWindow))) &&
                            bounds(finalField) == current.field && stopRect(finalWindow) == globalStop &&
                            finalRoot.windowId == rootId && finalRoot.packageName?.toString() == ctx.packageName &&
                            bounds(finalRoot) == before.area && matches(AgentTab.CHAT, true) && safeWindow(true) &&
                            keyboardTop(inst, activity) == top)
                        check(ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                        fun transitionOwned(): Boolean {
                            val expectIme = keyboardTop(inst, activity) != null
                            val rootNow = ui.rootInActiveWindow ?: return false
                            return matches(AgentTab.CHAT, true) && safeWindow(expectIme) &&
                                rootNow.windowId == rootId && rootNow.packageName?.toString() == ctx.packageName &&
                                bounds(rootNow) == before.area
                        }
                        check(transitionOwned()) { "Narrow post-Back owner changed; no Stop" }
                        val dismissalDeadline = SystemClock.uptimeMillis() + 8_000
                        var stable = 0
                        while (SystemClock.uptimeMillis() < dismissalDeadline) {
                            check(transitionOwned()) { "Narrow IME transition owner changed; no Stop" }
                            val w = if (keyboardTop(inst, activity) == null) owned(AgentTab.CHAT, true) else null
                            val r = w?.let { stopRect(it) }
                            stable = if (w != null && w.area == before.area && r != null && r == chatStop &&
                                (if (inline) inlineFull(w, r) else r == globalStop)) stable + 1 else 0
                            if (stable >= 2) break
                            SystemClock.sleep(120)
                        }
                        check(stable >= 2 && transitionOwned() && keyboardTop(inst, activity) == null) {
                            "Narrow original Stop not restored; no Stop"
                        }
                        marker("FALLBACK_IME_DISMISSED_ORIGINAL_STOP")
                    }
                    if (scenario == "ime") {
                        // Real keyboard: exact editable synthetic draft, trusted
                        // OS IME window/inset, actual global Stop above its top.
                        val preImeWindow = checkNotNull(owned(AgentTab.CHAT, true))
                        val preImeField = checkNotNull(select(preImeWindow,
                            { it.isEditable && it.text?.toString() == draft }, false))
                        val preImeRect = bounds(preImeField)
                        check(!preImeRect.isEmpty && preImeWindow.area.contains(preImeRect) &&
                            preImeRect.width() >= minTouch && preImeRect.height() >= minTouch &&
                            stopRect(preImeWindow) == chatStop)
                        val warningLabel = if (ar) "اختر وجهة المسودة قبل الإرسال. لم يتغير نصها."
                            else "Choose a destination for this draft before sending. Its text is unchanged."
                        val chooseChatLabel = if (ar) "اختيار المحادثة للمسودة المستعادة" else "Choose Chat for restored draft"
                        val chooseAgentLabel = if (ar) "اختيار الوكيل للمسودة المستعادة" else "Choose Agent for restored draft"
                        fun warningBounds(win: ActiveWindow): Rect? =
                            win.nodes.filter { n -> exact(n, warningLabel) && n.isVisibleToUser &&
                                n.windowId == rootId && n.packageName?.toString() == ctx.packageName
                            }.map { bounds(it) }.distinct().singleOrNull()?.takeIf { !it.isEmpty && win.area.contains(it) }
                        val preWarning = checkNotNull(warningBounds(preImeWindow))
                        val preChatChoice = checkNotNull(fullRect(preImeWindow, chooseChatLabel))
                        val preAgentChoice = checkNotNull(fullRect(preImeWindow, chooseAgentLabel))
                        check(!Rect.intersects(preChatChoice, preAgentChoice) &&
                            !Rect.intersects(preWarning, preChatChoice) && !Rect.intersects(preWarning, preAgentChoice))
                        fun rectCode(rect: Rect): String = "${rect.left}:${rect.top}:${rect.right}:${rect.bottom}"
                        val requiredGlyphs = warningLabel.indices.filter { !warningLabel[it].isWhitespace() }
                        val charKey = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
                        fun warningCharacterBounds(expectIme: Boolean, expectedRoot: Rect, expectedWarning: Rect,
                                                   expectedTop: Int?): List<android.graphics.RectF?>? {
                            val w = owned(AgentTab.CHAT, true, ime = expectIme) ?: return null
                            val top = keyboardTop(inst, activity)
                            if (w.area != expectedRoot || top != expectedTop) return null
                            fun exactWarning(window: ActiveWindow): AccessibilityNodeInfo? =
                                window.nodes.filter { n -> n.isVisibleToUser && n.text?.toString() == warningLabel &&
                                    n.windowId == rootId && n.packageName?.toString() == ctx.packageName &&
                                    !bounds(n).isEmpty && window.area.contains(bounds(n)) }.singleOrNull()
                            val first = exactWarning(w) ?: return null
                            val area = bounds(first)
                            if (area != expectedWarning) return null
                            val fresh = owned(AgentTab.CHAT, true, ime = expectIme) ?: return null
                            val node = exactWarning(fresh) ?: return null
                            val active = ui.rootInActiveWindow ?: return null
                            if (fresh.area != w.area || bounds(node) != area ||
                                active.windowId != rootId || active.packageName?.toString() != ctx.packageName ||
                                bounds(active) != w.area || keyboardTop(inst, activity) != top ||
                                !matches(AgentTab.CHAT, true) || !safeWindow(expectIme) ||
                                charKey !in node.availableExtraData) return null
                            val args = Bundle().apply {
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
                                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, warningLabel.length)
                            }
                            val values = try {
                                if (!node.refreshWithExtraData(charKey, args)) return null
                                node.extras.getParcelableArray(charKey)?.toList()
                            } catch (_: Exception) {
                                return null
                            } ?: return null
                            val verified = owned(AgentTab.CHAT, true, ime = expectIme) ?: return null
                            val verifiedNode = exactWarning(verified) ?: return null
                            if (verified.area != fresh.area || bounds(verifiedNode) != area || bounds(node) != area ||
                                node.windowId != rootId || node.packageName?.toString() != ctx.packageName ||
                                node.text?.toString() != warningLabel || values.size != warningLabel.length ||
                                keyboardTop(inst, activity) != top) return null
                            return values.map { value ->
                                (value as? android.graphics.RectF)?.takeIf { r ->
                                    r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite() &&
                                    !r.isEmpty && r.left >= area.left - 1f && r.top >= area.top - 1f &&
                                    r.right <= area.right + 1f && r.bottom <= area.bottom + 1f &&
                                    (top == null || r.bottom <= top + 1f)
                                }?.let { android.graphics.RectF(it) }
                            }
                        }
                        val preChars = warningCharacterBounds(false, preImeWindow.area, preWarning, null)
                        val preGlyphCount = requiredGlyphs.count { preChars?.get(it) != null }
                        scalar("PRE_IME_GLYPHS,${requiredGlyphs.size},$preGlyphCount")
                        scalar("PRE_IME_FIELD,${rectCode(preImeRect)}")
                        scalar("PRE_IME_REVIEW,${rectCode(preWarning)},${rectCode(preChatChoice)},${rectCode(preAgentChoice)}")
                        // Distinct input method: one exact app-owned accessibility
                        // focus request, not a physical tap and not a popup exemption.
                        // The keyboard and strict original window gate must still be
                        // independently established before any following action.
                        val focusWindow = owned(AgentTab.CHAT, true)
                        val focusNode = focusWindow?.let { w ->
                            w.nodes.filter { n -> n.isVisibleToUser && n.isEditable &&
                                n.text?.toString() == draft && n.windowId == rootId &&
                                n.packageName?.toString() == ctx.packageName }.singleOrNull()
                        }
                        val focusRoot = ui.rootInActiveWindow
                        val focusReady = focusWindow != null && focusWindow.area == preImeWindow.area &&
                            focusNode != null && focusRoot != null && focusRoot.windowId == rootId &&
                            focusRoot.packageName?.toString() == ctx.packageName && bounds(focusRoot) == focusWindow.area &&
                            bounds(focusNode) == preImeRect && focusWindow.area.contains(preImeRect) &&
                            focusNode.isEnabled && focusNode.isFocusable && !focusNode.isFocused &&
                            focusNode.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS } &&
                            matches(AgentTab.CHAT, true) && keyboardTop(inst, activity) == null && safeWindow(false)
                        if (!focusReady || !focusNode!!.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                            inst.sendStatus(2, Bundle().apply {
                                putString("agent_ime_result", "$language,$profile,$scenario,FOCUS_ACTION_NOT_PROVEN")
                            })
                            return@withFixtureLocale
                        }
                        marker("EXACT_SEMANTIC_FOCUS_REQUESTED")
                        data class ImeGateSample(
                            val row: String, val reason: String, val passStop: Rect?, val top: Int?, val rootRect: Rect?,
                            val glyphMatched: Boolean, val geometry: List<Rect?>
                        )
                        fun bit(value: Boolean): Int = if (value) 1 else 0
                        fun rectText(rect: Rect?): String = rect?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE"
                        fun captureText(rect: AgentCapturedBounds?): String =
                            rect?.let { "${it.left}:${it.top}:${it.right}:${it.bottom}" } ?: "NONE"
                        fun capturedUnion(entries: List<AgentCapturedNode>): String {
                            val areas = entries.filter { it.visible && !it.area.empty }.map { it.area }
                            return if (areas.isEmpty()) "NONE" else
                                "${areas.minOf { it.left }}:${areas.minOf { it.top }}:${areas.maxOf { it.right }}:${areas.maxOf { it.bottom }}"
                        }
                        fun navVisible(win: ActiveWindow): Boolean = win.nodes.any {
                            it.isVisibleToUser && !bounds(it).isEmpty && it.viewIdResourceName == "silentexec_nav_agent"
                        }
                        // Retain every original acceptance condition exactly. The
                        // independent scalar probes below never grant permission
                        // to touch anything when the existing owner gate fails.
                        fun originalImeStop(win: ActiveWindow, top: Int?): Rect? {
                            val r = stopRect(win) ?: return null
                            val field = select(win, { n -> n.isEditable && n.text?.toString() == draft }, false)
                            return r.takeIf { top != null && field != null && !bounds(field).isEmpty &&
                                bounds(field).bottom <= top && r == globalStop && r.bottom <= top && !navVisible(win) }
                        }
                        fun panelIndex(win: ActiveWindow): Int? {
                            if (win.nodes.size != win.captured.size) return null
                            val index = win.captured.indices.filter { i ->
                                val entry = win.captured[i]
                                entry.viewId == "silentexec_compact_review_composer_scroll" && entry.visible &&
                                    entry.windowId == rootId && entry.packageName == ctx.packageName && !entry.area.empty
                            }.singleOrNull() ?: return null
                            val node = win.nodes[index]
                            val area = bounds(node)
                            return index.takeIf { node.viewIdResourceName == "silentexec_compact_review_composer_scroll" &&
                                node.isVisibleToUser && node.isEnabled && node.isScrollable &&
                                node.windowId == rootId && node.packageName?.toString() == ctx.packageName &&
                                !area.isEmpty && win.area.contains(area) &&
                                area.agentCapturedBounds() == win.captured[index].area }
                        }
                        fun panelNode(win: ActiveWindow): AccessibilityNodeInfo? = panelIndex(win)?.let { win.nodes[it] }
                        fun belongsToPanel(win: ActiveWindow, target: Int, panel: Int): Boolean {
                            if (target !in win.captured.indices || panel !in 0 until target) return false
                            var index = target
                            while (index > 0) {
                                val parent = win.captured[index].parentIndex
                                if (parent !in 0 until index) return false
                                if (parent == panel) return true
                                index = parent
                            }
                            return false
                        }
                        data class ReviewLayout(val warning: Rect?, val chat: Rect?, val agent: Rect?, val field: Rect?, val panel: Rect?)
                        fun reviewLayout(win: ActiveWindow): ReviewLayout = ReviewLayout(
                            warningBounds(win), fullRect(win, chooseChatLabel), fullRect(win, chooseAgentLabel),
                            win.nodes.filter { n -> n.isVisibleToUser && n.isEditable && n.isFocused &&
                                n.text?.toString() == draft && n.windowId == rootId &&
                                n.packageName?.toString() == ctx.packageName }.singleOrNull()?.let { bounds(it) },
                            panelNode(win)?.let { bounds(it) }
                        )
                        fun layoutFull(layout: ReviewLayout, stop: Rect?, top: Int?): Boolean {
                            val warning = layout.warning ?: return false
                            val chat = layout.chat ?: return false
                            val agent = layout.agent ?: return false
                            val field = layout.field ?: return false
                            val panel = layout.panel ?: return false
                            val mirroredOrder = if (ar) agent.right <= chat.left && chat.right <= warning.left
                                else warning.right <= chat.left && chat.right <= agent.left
                            if (stop == null || top == null || warning.isEmpty || panel.isEmpty || panel.bottom > top ||
                                panel.top < stop.bottom || warning.width() >= preWarning.width() || warning.height() < preWarning.height() ||
                                !mirroredOrder || minOf(chat.bottom, agent.bottom) <= maxOf(chat.top, agent.top) ||
                                !listOf(warning, chat, agent, field).all { panel.contains(it) } ||
                                field.width() < minTouch || field.height() < minTouch ||
                                chat.width() < minTouch || chat.height() < minTouch ||
                                agent.width() < minTouch || agent.height() < minTouch) return false
                            val regions = listOf(stop, warning, chat, agent, field)
                            return regions.all { !it.isEmpty && it.bottom <= top } &&
                                regions.indices.none { i -> (0 until i).any { j -> Rect.intersects(regions[i], regions[j]) } }
                        }
                        fun productImeStop(win: ActiveWindow, top: Int?): Rect? {
                            val stop = originalImeStop(win, top) ?: return null
                            return stop.takeIf { layoutFull(reviewLayout(win), stop, top) }
                        }
                        fun observeIme(): ImeGateSample {
                            assertOffline(inst)
                            val state = matches(AgentTab.CHAT, true)
                            val top = keyboardTop(inst, activity)
                            val windows = ui.windows
                            val listOk = windows.isNotEmpty() && windows.size <= 16 &&
                                windows.map { it.id }.distinct().size == windows.size
                            var ownActive = 0
                            var ownFocused = 0
                            var imeCount = 0
                            var trustedIme = 0
                            var imeActive = 0
                            var imeFocused = 0
                            var infrastructure = 0
                            var other = 0
                            val inventory = mutableListOf<String>()
                            if (listOk) for (window in windows) {
                                // Window metadata only: never log package names,
                                // titles, labels, or traverse foreign/IME content.
                                val pkg = window.root?.packageName?.toString()
                                val role = when {
                                    pkg.isNullOrBlank() -> "MISSING"
                                    pkg == ctx.packageName -> "OWN"
                                    pkg == configuredImePackage && !configuredImePackage.isNullOrBlank() -> "CONFIGURED_IME"
                                    pkg == "android" -> "ANDROID"
                                    pkg == "com.android.systemui" -> "SYSTEMUI"
                                    else -> "OTHER"
                                }
                                val type = when (window.type) {
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ACCESSIBILITY_OVERLAY"
                                    android.view.accessibility.AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "DIVIDER"
                                    else -> "OTHER_TYPE"
                                }
                                val windowRect = Rect().also(window::getBoundsInScreen)
                                inventory += "$type:$role:${bit(window.isActive)}:${bit(window.isFocused)}:${rectCode(windowRect)}"
                                when {
                                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                                        window.id == rootId && pkg == ctx.packageName -> {
                                        if (window.isActive) ownActive++
                                        if (window.isFocused) ownFocused++
                                    }
                                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> {
                                        imeCount++
                                        if (!configuredImePackage.isNullOrBlank() && pkg == configuredImePackage) trustedIme++
                                        if (window.isActive) imeActive++
                                        if (window.isFocused) imeFocused++
                                    }
                                    window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM &&
                                        pkg in setOf("android", "com.android.systemui") && !window.isActive && !window.isFocused -> infrastructure++
                                    else -> other++
                                }
                            }
                            val active = ui.rootInActiveWindow
                            val activeRole = when (active?.packageName?.toString()) {
                                null -> "NONE"
                                ctx.packageName -> "OWN"
                                configuredImePackage -> if (configuredImePackage.isNullOrBlank()) "OTHER" else "IME"
                                "android", "com.android.systemui" -> "SYSTEM"
                                else -> "OTHER"
                            }
                            val rootSame = activeRole == "OWN" && active?.windowId == rootId
                            val rootRect = if (rootSame && active != null) bounds(active) else null
                            // Read only a complete, active, app-owned synthetic
                            // root. Never traverse a keyboard or foreign tree.
                            val raw = if (rootSame) snapshot(inst)?.takeIf {
                                it.id == rootId && it.packageName == ctx.packageName
                            } else null
                            val safe = safeWindow(true)
                            val ownedIme = owned(AgentTab.CHAT, true, ime = true)
                            val passCandidate = ownedIme?.let { originalImeStop(it, keyboardTop(inst, activity)) }
                            val productCandidate = ownedIme?.let { productImeStop(it, keyboardTop(inst, activity)) }
                            val stopEntries = raw?.captured?.filter { it.text == stopLabel || it.description == stopLabel }.orEmpty()
                            val visibleStops = stopEntries.filter { it.visible && !it.area.empty }
                            val stopRaw = visibleStops.map { it.area }.distinct().singleOrNull()
                            val candidate = raw?.let { window ->
                                if (visibleStops.map { it.area }.distinct().size == 1)
                                    select(window, { exact(it, stopLabel) }, true)?.let { bounds(it) }
                                else null
                            }
                            val full = raw?.let { stopRect(it) }
                            val fieldEntries = raw?.let { window ->
                                window.nodes.indices.filter { i ->
                                    window.nodes[i].isEditable && window.nodes[i].text?.toString() == draft
                                }.map { window.captured[it] }
                            }.orEmpty()
                            val visibleFields = fieldEntries.filter { it.visible && !it.area.empty }
                            val fieldRaw = visibleFields.map { it.area }.distinct().singleOrNull()
                            val fieldRect = raw?.let { window ->
                                if (visibleFields.map { it.area }.distinct().size == 1)
                                    select(window, { n -> n.isEditable && n.text?.toString() == draft }, false)?.let { bounds(it) }
                                else null
                            }
                            val stopAbove = top != null && full != null && full.bottom <= top
                            val fieldAbove = top != null && fieldRect != null && !fieldRect.isEmpty && fieldRect.bottom <= top
                            val fieldSameSize = fieldRect != null && !fieldRect.isEmpty &&
                                fieldRect.width() == preImeRect.width() && fieldRect.height() == preImeRect.height()
                            val nav = raw?.let { navVisible(it) }
                            val layout = raw?.let { reviewLayout(it) }
                            val measuredLayoutFull = state && rootSame && raw != null && full == globalStop &&
                                nav == false && stopAbove && fieldAbove && layout != null && layoutFull(layout, full, top)
                            val original = passCandidate?.takeIf { state && top != null && safe &&
                                raw != null && full == it && stopAbove && fieldAbove && nav == false }
                            val pass = productCandidate?.takeIf { original == it && measuredLayoutFull }
                            val postChars = if (ownedIme != null && safe && measuredLayoutFull && top != null)
                                layout?.warning?.let { warningCharacterBounds(true, ownedIme.area, it, top) }
                                else null
                            val postGlyphCount = requiredGlyphs.count { postChars?.get(it) != null }
                            val matchedGlyphs = requiredGlyphs.count { i ->
                                val before = preChars?.get(i)
                                val after = postChars?.get(i)
                                before != null && after != null &&
                                    kotlin.math.abs(before.height() - after.height()) <= 1f &&
                                    after.width() >= before.width() - 1f
                            }
                            // Reflow and Arabic shaping invalidate per-character width equality
                            // across the previous layout. Keep that comparison diagnostic only.
                            // Compose exposes character boxes with the line's vertical bounds;
                            // require complete positive post-layout coverage and full line bands.
                            val postBands = requiredGlyphs.mapNotNull { postChars?.get(it) }
                                .map { kotlin.math.round(it.top).toInt() to kotlin.math.round(it.bottom).toInt() }
                                 .distinct().sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
                            // SilentExecTheme bodySmall is 12sp/18sp. Line-height
                            // trimming and fallback fonts can differ; the actual
                            // scaled font size is a conservative positive-band floor.
                            val minGlyphBand = kotlin.math.floor(android.util.TypedValue.applyDimension(
                                android.util.TypedValue.COMPLEX_UNIT_SP, 12f, activity.resources.displayMetrics
                            )).toInt().coerceAtLeast(1) - 1
                            val warningRect = layout?.warning
                            val fullBands = warningRect != null && postBands.isNotEmpty() &&
                                postBands.all { it.second - it.first >= minGlyphBand } &&
                                kotlin.math.abs(postBands.first().first - warningRect.top) <= 1 &&
                                kotlin.math.abs(postBands.last().second - warningRect.bottom) <= 1 &&
                                postBands.zipWithNext().all { (a, b) -> kotlin.math.abs(a.second - b.first) <= 1 }
                            val glyphStatus = when {
                                !safe || ownedIme == null -> "NOT_TRUSTED"
                                postChars == null -> "UNAVAILABLE"
                                postGlyphCount != requiredGlyphs.size || !fullBands -> "INCOMPLETE"
                                else -> "POST_LAYOUT_PROVEN"
                            }
                            val reviewLabels = if (ar) setOf("اختر وجهة المسودة قبل الإرسال. لم يتغير نصها.",
                                "اختيار المحادثة للمسودة المستعادة", "اختيار الوكيل للمسودة المستعادة")
                                else setOf("Choose a destination for this draft before sending. Its text is unchanged.",
                                    "Choose Chat for restored draft", "Choose Agent for restored draft")
                            val review = raw?.captured?.filter { it.text in reviewLabels || it.description in reviewLabels }.orEmpty()
                            val toolbar = raw?.captured?.filter { it.visible && !it.area.empty &&
                                (it.text in toolbarLabels || it.description in toolbarLabels) }.orEmpty()
                            val reason = when {
                                pass != null && glyphStatus == "POST_LAYOUT_PROVEN" -> "PRODUCT_IME_READY"
                                pass != null -> "GEOMETRY_IME_READY"
                                original != null && !measuredLayoutFull -> "REVIEW_FIELD_GEOMETRY_NOT_PROVEN"
                                !state -> "STATE_NOT_PROVEN"
                                top == null -> "IME_NOT_OBSERVED"
                                !safe -> "OWNERSHIP_GATE_NOT_PROVEN"
                                raw == null -> "OWNED_SNAPSHOT_NOT_PROVEN"
                                full == null -> "STOP_NOT_PROVEN"
                                full != globalStop -> "GLOBAL_RECT_MISMATCH"
                                !stopAbove -> "STOP_ABOVE_NOT_PROVEN"
                                fieldRect == null -> "FIELD_NOT_PROVEN"
                                !fieldAbove -> "FIELD_ABOVE_NOT_PROVEN"
                                nav != false -> "NAV_HIDDEN_NOT_PROVEN"
                                else -> "ORIGINAL_GATE_NOT_PROVEN"
                            }
                            val row = listOf(
                                "state=${bit(state)}", "imeTop=${top ?: -1}", "windows=${windows.size}", "unique=${bit(listOk)}",
                                "configuredIme=${bit(!configuredImePackage.isNullOrBlank())}",
                                "ownActive=$ownActive", "ownFocused=$ownFocused", "imeCount=$imeCount",
                                "trustedIme=$trustedIme", "imeActive=$imeActive", "imeFocused=$imeFocused",
                                "infra=$infrastructure", "other=$other", "safe=${bit(safe)}",
                                "activeRole=$activeRole", "rootSame=${bit(rootSame)}", "rootRect=${rectText(rootRect)}",
                                "snapshot=${bit(raw != null)}", "owned=${bit(ownedIme != null)}",
                                "stopCount=${if (raw == null) -1 else stopEntries.size}",
                                "stopVisible=${if (raw == null) -1 else visibleStops.size}",
                                "stopRaw=${captureText(stopRaw)}", "stopCandidate=${rectText(candidate)}",
                                "stopFull=${rectText(full)}", "sameGlobal=${bit(full == globalStop)}", "stopAbove=${bit(stopAbove)}",
                                "fieldCount=${if (raw == null) -1 else fieldEntries.size}",
                                "fieldVisible=${if (raw == null) -1 else visibleFields.size}",
                                "fieldRaw=${captureText(fieldRaw)}", "fieldRect=${rectText(fieldRect)}", "fieldAbove=${bit(fieldAbove)}",
                                "fieldSameSize=${bit(fieldSameSize)}", "navVisible=${if (nav == null) -1 else bit(nav)}", "reviewRect=${capturedUnion(review)}",
                                "toolbarCount=${if (raw == null) -1 else toolbar.size}",
                                "warningRect=${rectText(layout?.warning)}", "chatChoiceRect=${rectText(layout?.chat)}",
                                "agentChoiceRect=${rectText(layout?.agent)}", "layoutFieldRect=${rectText(layout?.field)}",
                                "panelRect=${rectText(layout?.panel)}",
                                "layoutFull=${bit(measuredLayoutFull)}", "originalPass=${bit(original != null)}",
                                "geometryPass=${bit(pass != null)}", "glyphStatus=$glyphStatus", "postGlyphCount=$postGlyphCount",
                                "matchedGlyphs=$matchedGlyphs", "minGlyphBand=$minGlyphBand",
                                "glyphBands=${if (postBands.isEmpty()) "NONE" else postBands.joinToString("|") { "${it.first}:${it.second}" }}",
                                "fullGlyphBands=${bit(fullBands)}", "inventory=${if (listOk) inventory.sorted().joinToString("|") else "NONE"}",
                                "reason=$reason"
                            ).joinToString(",")
                            return ImeGateSample(row, reason, pass, top, rootRect, glyphStatus == "POST_LAYOUT_PROVEN",
                                listOf(rootRect, layout?.panel, layout?.warning, layout?.chat, layout?.agent, layout?.field, full))
                        }
                        fun imeResult(value: String) {
                            assertOffline(inst)
                            inst.sendStatus(2, Bundle().apply { putString("agent_ime_result", "$language,$profile,$scenario,$value") })
                        }
                        val imeDeadline = SystemClock.uptimeMillis() + 8_000
                        var previous: ImeGateSample? = null
                        var stable: ImeGateSample? = null
                        var accepted: ImeGateSample? = null
                        for (index in 1..20) {
                            if (SystemClock.uptimeMillis() >= imeDeadline) break
                            val sample = observeIme()
                            inst.sendStatus(2, Bundle().apply {
                                putString("agent_ime_gate", "$language,$profile,$scenario,$index,${sample.row}")
                            })
                            if (sample == previous) {
                                stable = sample
                                if (sample.passStop != null) {
                                    accepted = sample
                                    break
                                }
                            } else stable = null
                            previous = sample
                            SystemClock.sleep(250)
                        }
                        var proof = accepted
                        if (proof == null) {
                            // Diagnostic completion only, NOT acceptance. No
                            // keyboard Back, Stop or other action after failure.
                            imeResult(stable?.reason ?: "NO_STABLE_SAMPLE")
                            return@withFixtureLocale
                        }
                        val initialReadability = proof!!.glyphMatched
                        val initialGeometry = proof!!.geometry
                        val initialTop = proof!!.top
                        // The action row may sit below the keyboard viewport.
                        // Prove it is reachable without invoking any of its actions.
                        // All scrolls are semantic, bounded, exact own-panel actions.
                        val actionLabels = if (ar) listOf("إرفاق ملف أو صورة", "التبديل إلى وضع الوكيل", "إدخال صوتي", "إيقاف")
                            else listOf("Attach file or image", "Switch to Agent mode", "Voice input", "Stop")
                        data class ScrollCheck(val window: ActiveWindow?, val reason: String)
                        fun inspectScrollWindow(): ScrollCheck {
                            val w = owned(AgentTab.CHAT, true, ime = true)
                                ?: return ScrollCheck(null, "OWNED_GATE")
                            val top = keyboardTop(inst, activity) ?: return ScrollCheck(w, "IME_TOP")
                            val panel = panelNode(w) ?: return ScrollCheck(w, "PANEL_NODE")
                            val reason = when {
                                w.area != proof?.rootRect -> "ROOT_AREA"
                                top != proof?.top -> "IME_CHANGED"
                                stopRect(w) != globalStop -> "GLOBAL_STOP"
                                globalStop.bottom > top -> "STOP_BELOW"
                                bounds(panel).bottom > top || bounds(panel).top < globalStop.bottom -> "PANEL_BOUNDS"
                                navVisible(w) -> "NAV_VISIBLE"
                                else -> "READY"
                            }
                            return ScrollCheck(w, reason)
                        }
                        fun scrollWindow(): ActiveWindow? = inspectScrollWindow().let {
                            it.window.takeIf { _ -> it.reason == "READY" }
                        }
                        // Fixed categorical diagnostics only. No raw text,
                        // package names, keyboard nodes or foreign content.
                        data class ModeActionNode(
                            val depth: Int, val rect: Rect, val owned: Boolean, val visible: Boolean,
                            val enabled: Boolean, val clickable: Boolean, val advertised: Boolean,
                            val roleButton: Boolean, val stateMatches: Boolean, val descendant: Boolean, val same: Boolean
                        )
                        data class ModeActionProof(val label: ModeActionNode, val target: ModeActionNode)
                        fun modeActionChain(w: ActiveWindow, panel: Int): List<ModeActionNode> {
                            if (w.nodes.size != w.captured.size) return emptyList()
                            val label = actionLabels[1]
                            var index = w.captured.indices.filter { i ->
                                val e = w.captured[i]
                                e.visible && !e.area.empty && e.windowId == rootId && e.packageName == ctx.packageName &&
                                    (e.text == label || e.description == label)
                            }.singleOrNull() ?: return emptyList()
                            if (!exact(w.nodes[index], label)) return emptyList()
                            val result = mutableListOf<ModeActionNode>()
                            for (depth in 0..8) {
                                if (index !in w.captured.indices || index == panel || !belongsToPanel(w, index, panel)) break
                                val e = w.captured[index]
                                val n = w.nodes[index]
                                val rect = bounds(n)
                                val ownsNode = e.windowId == rootId && e.packageName == ctx.packageName &&
                                    n.windowId == rootId && n.packageName?.toString() == ctx.packageName
                                val same = !rect.isEmpty && rect.agentCapturedBounds() == e.area
                                val visible = e.visible && n.isVisibleToUser
                                result += ModeActionNode(depth, rect, ownsNode, visible, n.isEnabled, n.isClickable,
                                    n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK },
                                    n.className?.toString() == "android.widget.Button",
                                    android.os.Build.VERSION.SDK_INT >= 30 &&
                                        n.stateDescription?.toString() == (if (ar) "محادثة" else "Chat"),
                                    belongsToPanel(w, index, panel), same)
                                if (!ownsNode || !visible || !same || n.isClickable ||
                                    n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) break
                                val parent = e.parentIndex
                                if (parent !in 0 until index) break
                                index = parent
                            }
                            return result
                        }
                        fun modeActionProof(w: ActiveWindow, panelIndex: Int): ModeActionProof? {
                            val chain = modeActionChain(w, panelIndex)
                            val label = chain.firstOrNull() ?: return null
                            val panel = bounds(w.nodes[panelIndex])
                            if (label.rect.width() < minTouch || label.rect.height() < minTouch ||
                                !panel.contains(label.rect) || Rect.intersects(globalStop, label.rect)) return null
                            for (candidate in chain) {
                                // No disabled, clipped, ambiguous or coarse ancestor
                                // may stand in for the exact same mode control.
                                if (!candidate.owned || !candidate.visible || !candidate.enabled ||
                                    !candidate.descendant || !candidate.same || candidate.rect != label.rect) return null
                                if (candidate.clickable || candidate.advertised) {
                                    // The corrected production control must expose
                                    // its label, role, state and action on one node.
                                    // Ancestors remain diagnostic only.
                                    return if (candidate.depth == 0 && candidate.clickable && candidate.advertised &&
                                        candidate.roleButton && candidate.stateMatches)
                                        ModeActionProof(label, candidate) else null
                                }
                            }
                            return null
                        }
                        fun modeNodeCode(node: ModeActionNode): String =
                            "${node.depth}:${bit(node.owned)}:${bit(node.visible)}:${bit(node.enabled)}:" +
                                "${bit(node.clickable)}:${bit(node.advertised)}:${bit(node.roleButton)}:${bit(node.stateMatches)}:" +
                                "${bit(node.descendant)}:${bit(node.same)}:${rectCode(node.rect)}"
                        data class ScrollProbeSample(
                            val reason: String, val row: String, val state: Boolean, val safe: Boolean,
                            val top: Int?, val root: Rect?, val stop: Rect?, val panel: Rect?,
                            val panelExact: Boolean, val forward: Boolean, val backward: Boolean
                        )
                        fun captureScrollProbe(check: ScrollCheck): ScrollProbeSample {
                            assertOffline(inst)
                            val w = check.window
                            val panel = w?.let { panelIndex(it) }
                            val node = if (w != null && panel != null) w.nodes[panel] else null
                            val rawIndex = w?.let { window ->
                                window.captured.indices.filter { i ->
                                    val e = window.captured[i]
                                    e.viewId == "silentexec_compact_review_composer_scroll" &&
                                        e.windowId == rootId && e.packageName == ctx.packageName
                                }.singleOrNull()
                            }
                            val rawNode = if (w != null && rawIndex != null) w.nodes[rawIndex].takeIf {
                                it.windowId == rootId && it.packageName?.toString() == ctx.packageName &&
                                    it.viewIdResourceName == "silentexec_compact_review_composer_scroll"
                            } else null
                            val rawRect = rawNode?.let { bounds(it) }
                            val rawSame = w != null && rawIndex != null && rawRect != null &&
                                rawRect.agentCapturedBounds() == w.captured[rawIndex].area
                            fun explicitlyAdvertised(action: Int): Int =
                                bit(rawNode?.actionList?.any { it.id == action } == true)
                            val panelCandidates = w?.captured?.count { it.viewId == "silentexec_compact_review_composer_scroll" } ?: -1
                            val actionRows = actionLabels.mapIndexed { i, label ->
                                if (w == null) "$i:-1:-1:0:0:0:0:0:NONE"
                                else {
                                    val entries = w.captured.indices.filter { index ->
                                        val e = w.captured[index]
                                        e.windowId == rootId && e.packageName == ctx.packageName &&
                                            (e.text == label || e.description == label)
                                    }
                                    val visible = entries.filter { index -> w.captured[index].visible && !w.captured[index].area.empty }
                                    val index = visible.singleOrNull()
                                    val target = index?.let { w.nodes[it] }
                                    val rect = target?.let { bounds(it) }
                                    val same = index != null && target != null && rect != null &&
                                        exact(target, label) && target.isVisibleToUser && target.windowId == rootId &&
                                        target.packageName?.toString() == ctx.packageName &&
                                        rect.agentCapturedBounds() == w.captured[index].area
                                    "$i:${entries.size}:${visible.size}:${bit(index != null && panel != null && belongsToPanel(w, index, panel))}:" +
                                        "${bit(target?.isEnabled == true)}:${bit(target?.isClickable == true)}:" +
                                        "${bit(target?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true)}:${bit(same)}:${rectText(rect)}"
                                }
                            }
                            val state = matches(AgentTab.CHAT, true)
                            val safe = safeWindow(true)
                            val top = keyboardTop(inst, activity)
                            val root = w?.area?.let { Rect(it) }
                            val stop = w?.let { stopRect(it) }
                            val panelRect = node?.let { bounds(it) }
                            val visible = rawNode?.isVisibleToUser == true
                            val enabled = rawNode?.isEnabled == true
                            val scrollable = rawNode?.isScrollable == true
                            val forward = explicitlyAdvertised(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == 1
                            val backward = explicitlyAdvertised(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == 1
                            val row = "state=${bit(state)},safe=${bit(safe)},top=${top ?: -1},root=${rectText(root)}," +
                                "stop=${rectText(stop)},panelCount=$panelCandidates,panel=${rectText(panelRect)}," +
                                "rawPanel=${rectText(rawRect)},panelVisible=${bit(visible)},panelEnabled=${bit(enabled)}," +
                                "panelScrollable=${bit(scrollable)},panelSame=${bit(rawSame)}," +
                                "forward=${bit(forward)},backward=${bit(backward)}," +
                                "down=${explicitlyAdvertised(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)}," +
                                "up=${explicitlyAdvertised(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id)}," +
                                "actions=${actionRows.joinToString("|")}," +
                                "modeChain=${if (w == null || panel == null) "NONE" else modeActionChain(w, panel).joinToString("|") { modeNodeCode(it) }.ifEmpty { "NONE" }}"
                            return ScrollProbeSample(check.reason, row, state, safe, top, root, stop, panelRect,
                                panelCandidates == 1 && panelRect != null && rawRect == panelRect &&
                                    visible && enabled && scrollable && rawSame, forward, backward)
                        }
                        fun emitScrollProbe(phase: String, outcome: String, sample: ScrollProbeSample) {
                            assertOffline(inst)
                            inst.sendStatus(2, Bundle().apply {
                                putString("agent_ime_scroll_probe", "$language,$profile,$scenario,$phase,$outcome,${sample.reason},${sample.row}")
                            })
                        }
                        fun scrollProbe(phase: String, outcome: String, check: ScrollCheck = inspectScrollWindow()) =
                            emitScrollProbe(phase, outcome, captureScrollProbe(check))
                        fun probeOwnsCurrentPanel(sample: ScrollProbeSample): Boolean =
                            sample.reason == "READY" && sample.state && sample.safe && sample.top == proof?.top &&
                                sample.root == proof?.rootRect && sample.stop == globalStop && sample.panelExact &&
                                sample.panel == proof?.geometry?.getOrNull(1) && sample.top != null &&
                                globalStop.bottom <= sample.top && sample.panel != null &&
                                sample.panel.top >= globalStop.bottom && sample.panel.bottom <= sample.top
                        data class ActionRowProof(val areas: List<Rect>, val mode: ModeActionProof)
                        fun actionGeometry(w: ActiveWindow): ActionRowProof? {
                            val panelIndex = panelIndex(w) ?: return null
                            val panel = bounds(w.nodes[panelIndex])
                            val mode = modeActionProof(w, panelIndex) ?: return null
                            val areas = actionLabels.mapIndexed { slot, label ->
                                if (slot == 1) mode.target.rect
                                else {
                                    val index = w.captured.indices.filter { i ->
                                        val entry = w.captured[i]
                                        entry.visible && !entry.area.empty && entry.windowId == rootId &&
                                            entry.packageName == ctx.packageName &&
                                            (entry.text == label || entry.description == label)
                                    }.singleOrNull() ?: return null
                                    if (!belongsToPanel(w, index, panelIndex)) return null
                                    val node = w.nodes[index]
                                    val bounds = bounds(node)
                                    if (!exact(node, label) || !node.isVisibleToUser || node.windowId != rootId ||
                                        node.packageName?.toString() != ctx.packageName || !node.isEnabled || !node.isClickable ||
                                        node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK } ||
                                        bounds.agentCapturedBounds() != w.captured[index].area ||
                                        bounds.width() < minTouch || bounds.height() < minTouch ||
                                        !panel.contains(bounds) || Rect.intersects(globalStop, bounds)) return null
                                    bounds
                                }
                            }
                            return if (areas.indices.none { i -> (0 until i).any { j -> Rect.intersects(areas[i], areas[j]) } })
                                ActionRowProof(areas, mode) else null
                        }
                        var forwardScrolls = 0
                        var backwardScrolls = 0
                        fun scrollExact(action: Int): Boolean {
                            val phase = if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) "FORWARD" else "BACKWARD"
                            fun blocked(reason: String, observation: ScrollCheck = inspectScrollWindow()): Boolean {
                                scrollProbe(phase, reason, observation)
                                return false
                            }
                            if (action != AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && action != AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                                return blocked("UNSUPPORTED_ACTION")
                            val before = inspectScrollWindow()
                            val w = before.window?.takeIf { before.reason == "READY" } ?: return blocked("INITIAL_GATE", before)
                            val panel = panelNode(w) ?: return blocked("INITIAL_PANEL", before)
                            val area = bounds(panel)
                            val top = keyboardTop(inst, activity) ?: return blocked("INITIAL_TOP", before)
                            val freshCheck = inspectScrollWindow()
                            val fresh = freshCheck.window?.takeIf { freshCheck.reason == "READY" }
                                ?: return blocked("FRESH_GATE", freshCheck)
                            val node = panelNode(fresh) ?: return blocked("FRESH_PANEL", freshCheck)
                            // Freeze the diagnostic fields before the final
                            // ownership/action recheck. No logging or further
                            // input occurs between the final check and dispatch.
                            val pre = captureScrollProbe(freshCheck)
                            if (!probeOwnsCurrentPanel(pre)) {
                                emitScrollProbe(phase, "PRE_SCALAR_BLOCKED", pre)
                                return false
                            }
                            if (!(if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) pre.forward else pre.backward)) {
                                emitScrollProbe(phase, "ACTION_NOT_ADVERTISED", pre)
                                return false
                            }
                            val active = ui.rootInActiveWindow ?: return blocked("ACTIVE_ROOT", freshCheck)
                            if (fresh.area != w.area || bounds(node) != area ||
                                active.windowId != rootId || active.packageName?.toString() != ctx.packageName ||
                                bounds(active) != w.area || keyboardTop(inst, activity) != top ||
                                !matches(AgentTab.CHAT, true) || !safeWindow(true)) return blocked("FINAL_OWNER", freshCheck)
                            if (node.actionList.none { it.id == action }) return blocked("ACTION_NOT_ADVERTISED", freshCheck)
                            val acted = node.performAction(action)
                            // Immediately inspect the new state after dispatch.
                            // A blocked observation permanently ends this case.
                            val post = captureScrollProbe(inspectScrollWindow())
                            emitScrollProbe(phase, if (acted) "ACTION_TRUE" else "ACTION_FALSE", pre)
                            val postReady = probeOwnsCurrentPanel(post)
                            emitScrollProbe("POST_$phase", if (postReady) "POST_ACTION_READY" else "GATE_BLOCKED", post)
                            if (!postReady) return false
                            if (acted) {
                                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) forwardScrolls++ else backwardScrolls++
                            }
                            return acted
                        }
                        var scrollBlocked = false
                        fun awaitActions(phase: String): ActionRowProof? {
                            var previousRects: ActionRowProof? = null
                            var last = inspectScrollWindow()
                            val deadline = SystemClock.uptimeMillis() + 2_000
                            while (SystemClock.uptimeMillis() < deadline) {
                                last = inspectScrollWindow()
                                val w = last.window?.takeIf { last.reason == "READY" }
                                if (w == null) {
                                    scrollBlocked = true
                                    scrollProbe(phase, "GATE_BLOCKED", last)
                                    return null
                                }
                                val rects = actionGeometry(w)
                                if (rects != null && rects == previousRects) {
                                    scrollProbe(phase, "FULL_ACTION_ROW", last)
                                    return rects
                                }
                                previousRects = rects
                                SystemClock.sleep(100)
                            }
                            scrollProbe(phase, "ACTION_ROW_NOT_FULL", last)
                            return null
                        }
                        var reached = awaitActions("INITIAL_ACTIONS")
                        if (reached == null) {
                            if (scrollBlocked) {
                                imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                                return@withFixtureLocale
                            }
                            if (!scrollExact(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                                imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                                return@withFixtureLocale
                            }
                            reached = awaitActions("AFTER_FORWARD")
                        }
                        val reachedRectangles = reached
                        if (reachedRectangles == null) {
                            imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                            return@withFixtureLocale
                        }
                        val reachedWindow = scrollWindow()
                        val reachedPanel = reachedWindow?.let { panelNode(it) }?.let { bounds(it) }
                        val reachedStop = reachedWindow?.let { stopRect(it) }
                        val reachedTop = keyboardTop(inst, activity)
                        if (reachedPanel == null || reachedStop != globalStop || reachedTop == null ||
                            reachedTop != proof?.top || actionGeometry(reachedWindow!!) != reachedRectangles ||
                            !safeWindow(true) || !matches(AgentTab.CHAT, true)) {
                            imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                            return@withFixtureLocale
                        }
                        scalar("IME_ACTION_ROW,${rectCode(reachedPanel)},${rectCode(checkNotNull(reachedStop))},$reachedTop,${reachedRectangles.areas.joinToString(",") { rectCode(it) }}")
                        scalar("IME_MODE_ACTION,${modeNodeCode(reachedRectangles.mode.label)},${modeNodeCode(reachedRectangles.mode.target)}")
                        marker("IME_COMPOSER_ACTIONS_REACHABLE")
                        var restoreSampleIndex = 0
                        fun awaitRestored(): ImeGateSample? {
                            var previousSample: ImeGateSample? = null
                            val deadline = SystemClock.uptimeMillis() + 2_000
                            while (SystemClock.uptimeMillis() < deadline) {
                                val current = inspectScrollWindow()
                                if (current.reason != "READY") {
                                    scrollBlocked = true
                                    scrollProbe("RESTORE", "GATE_BLOCKED", current)
                                    return null
                                }
                                val sample = observeIme()
                                restoreSampleIndex++
                                inst.sendStatus(2, Bundle().apply {
                                    putString("agent_ime_restored", "$language,$profile,$scenario,$restoreSampleIndex,${sample.row}")
                                })
                                if (sample.passStop != null && sample == previousSample &&
                                    sample.geometry == initialGeometry && sample.top == initialTop) return sample
                                previousSample = sample
                                SystemClock.sleep(100)
                            }
                            return null
                        }
                        var restored = awaitRestored()
                        if (restored == null) {
                            if (scrollBlocked) {
                                imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                                return@withFixtureLocale
                            }
                            if (!scrollExact(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                                imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                                return@withFixtureLocale
                            }
                            restored = awaitRestored()
                        }
                        scrollProbe("RESTORE", if (restored != null) "EXACT_RESTORED" else "RESTORE_NOT_PROVEN")
                        proof = restored
                        if (proof == null) {
                            imeResult("SCROLL_REACHABILITY_NOT_PROVEN")
                            return@withFixtureLocale
                        }
                        scalar("IME_SCROLL_COUNTS,$forwardScrolls,$backwardScrolls")
                        marker("IME_REVIEW_AND_FOCUSED_FIELD_RESTORED")
                        val imeStop = checkNotNull(proof!!.passStop)
                        val imeTop = checkNotNull(proof!!.top)
                        val fresh = observeIme()
                        val imeWindow = owned(AgentTab.CHAT, true, ime = true)
                        if (fresh != proof || imeWindow == null || imeWindow.area != proof!!.rootRect ||
                            productImeStop(imeWindow, keyboardTop(inst, activity)) != imeStop ||
                            !matches(AgentTab.CHAT, true) || !safeWindow(true) ||
                            keyboardTop(inst, activity) != imeTop) {
                            imeResult("PRE_BACK_WINDOW_CHANGED")
                            return@withFixtureLocale
                        }
                        val imeRoot = ui.rootInActiveWindow
                        if (imeRoot == null || imeRoot.windowId != rootId ||
                            imeRoot.packageName?.toString() != ctx.packageName || bounds(imeRoot) != imeWindow.area) {
                            imeResult("PRE_BACK_WINDOW_CHANGED")
                            return@withFixtureLocale
                        }
                        check(ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                        scalar("IME_TOP,$imeTop,STOP_BOTTOM,${imeStop.bottom}")
                        marker("IME_GLOBAL_ABOVE_KEYBOARD")
                        awaitStop(AgentTab.CHAT, true) { win, r -> r == chatStop && inlineFull(win, r) }
                        marker("IME_DISMISSED_INLINE")
                        imeResult(if (initialReadability && proof!!.glyphMatched) "PRODUCT_IME_READY"
                            else "GEOMETRY_COMPLETE_READABILITY_UNPROVEN")
                    }
                    if (scenario == "tabs") {
                        // Navigate genuine destination tabs; no task, model, or
                        // permission changes. Only the exact existing Stop is used.
                        nav(AgentTab.CHAT, AgentTab.AGENT, true)
                        awaitStop(AgentTab.AGENT, true) { _, r -> r == globalStop }
                        marker("AGENT_REVISIT_GLOBAL")
                        nav(AgentTab.AGENT, AgentTab.MODELS, true)
                        awaitStop(AgentTab.MODELS, true) { _, r -> r == globalStop }
                        marker("MODELS_GLOBAL")
                        nav(AgentTab.MODELS, AgentTab.SETTINGS, true)
                        awaitStop(AgentTab.SETTINGS, true) { _, r -> r == globalStop }
                        marker("SETTINGS_GLOBAL")
                        tapOwned(AgentTab.SETTINGS, true, { exact(it, stopLabel) }, required = globalStop)
                        awaitState(AgentTab.SETTINGS, true, running = false)
                    } else {
                        tapOwned(AgentTab.CHAT, true, { exact(it, stopLabel) }, required = chatStop)
                        awaitState(AgentTab.CHAT, true, running = false)
                    }
                    val stoppedTab = if (scenario == "tabs") AgentTab.SETTINGS else AgentTab.CHAT
                    val stoppedDeadline = SystemClock.uptimeMillis() + 5_000
                    var absentCount = 0
                    while (SystemClock.uptimeMillis() < stoppedDeadline) {
                        val stopped = owned(stoppedTab, true, running = false)
                        absentCount = if (stopped != null && stopped.nodes.none {
                                fullyVisible(stopped, it) && exact(it, stopLabel)
                            }) absentCount + 1 else 0
                        if (absentCount >= 2) break
                        SystemClock.sleep(100)
                    }
                    check(absentCount >= 2) { "Retired Stop still visible or owned window not stable" }
                    marker("STOP_RETIRED_SAME_HISTORY_DRAFT")
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                    fixtureActivity = null
                    fixtureVm = null
                    assertOffline(inst)
                }
            }
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = oldFlags }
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
    private fun snapshot(inst: Instrumentation): ActiveWindow? {
        if (!ownsActivity(inst)) return null
        val pkg = inst.targetContext.packageName
        val ui = inst.uiAutomation
        val root = ui.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg) return null
        val id = root.windowId
        val info = ui.windows.singleOrNull {
            it.id == id && it.isActive && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return null
        if (info.root?.packageName?.toString() != pkg) return null
        val area = bounds(root)
        if (area.isEmpty) return null
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val captured = mutableListOf<AgentCapturedNode>()
        queue.add(root to -1)
        while (queue.isNotEmpty()) {
            if (nodes.size >= 512) error("Active application tree exceeded complete 512-node fixture budget")
            val (node, parentIndex) = queue.removeFirst()
            if (node.windowId != id || node.packageName?.toString() != pkg) return null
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
                queue.add((node.getChild(child) ?: return null) to index)
            }
        }
        val latest = ui.rootInActiveWindow ?: return null
        if (latest.windowId != id || latest.packageName?.toString() != pkg ||
            bounds(latest) != area || !ownsActivity(inst)) return null
        if (captured.first().area != area.agentCapturedBounds()) return null
        return ActiveWindow(id, area, pkg, nodes.toList(), captured.toList())
    }

    private fun exact(node: AccessibilityNodeInfo, label: String): Boolean =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun fullyVisible(window: ActiveWindow, node: AccessibilityNodeInfo): Boolean {
        val r = bounds(node)
        return node.isVisibleToUser && !r.isEmpty && window.area.contains(r)
    }

    private fun select(window: ActiveWindow, match: (AccessibilityNodeInfo) -> Boolean, actionable: Boolean): AccessibilityNodeInfo? {
        val candidates = window.nodes.filter { fullyVisible(window, it) && match(it) }.mapNotNull { node ->
            if (!actionable) node else generateSequence(node) { it.parent }
                .take(32).firstOrNull {
                    it.windowId == window.id && fullyVisible(window, it) && it.isClickable && it.isEnabled &&
                        it.actionList.any { a -> a.id == AccessibilityNodeInfo.ACTION_CLICK }
                }
        }.distinctBy { listOf(it.windowId, bounds(it), it.viewIdResourceName, it.className?.toString()) }
        check(candidates.size <= 1) { "Ambiguous exact control in active application window: ${candidates.size}" }
        return candidates.singleOrNull()
    }

    private fun awaitPresent(inst: Instrumentation, match: (AccessibilityNodeInfo) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            val window = snapshot(inst)
            if (window != null && window.nodes.any { fullyVisible(window, it) && match(it) }) return
            SystemClock.sleep(100)
        }
        error("Expected content not visible in complete owned active window")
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
        expectedVm: SilentExecSessionViewModel
    ): AgentViewportPin {
        var previous: AgentViewportPin? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val window = snapshot(inst)
            val viewport = if (window != null && ownsAgentViewport(inst, expectedActivity, expectedVm)) {
                select(window, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
            } else null
            val current = if (window != null && viewport != null) {
                AgentViewportPin(window.id, Rect(window.area), bounds(viewport))
            } else null
            if (current != null && current == previous) return current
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
            kotlin.math.ceil(48.0 * inst.targetContext.resources.displayMetrics.density).toInt()
        } else 0
        fun fullTouch(rect: Rect): Boolean = rect.width() >= minTouchPx && rect.height() >= minTouchPx
        fun stable(window: ActiveWindow, node: AccessibilityNodeInfo, viewport: Rect? = null): Target? {
            val r = bounds(node)
            if (!fullTouch(r) || (viewport != null && !viewport.contains(r))) return null
            SystemClock.sleep(120)
            val latest = snapshot(inst) ?: return null
            if (latest.id != window.id) return null
            val next = select(latest, match, actionable) ?: return null
            if (viewport != null) {
                val freshViewport = select(latest, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: return null
                if (bounds(freshViewport) != viewport || !viewport.contains(bounds(next))) return null
            }
            return if (bounds(next) == r && fullTouch(bounds(next))) {
                Target(window.id, r, match, actionable, viewport, minTouchPx)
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
        val pin = awaitAgentViewportPin(inst, deadline, expectedActivity, expectedVm)
        val expectedWindow = pin.windowId
        for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            for (attempt in 0 until 8) {
                check(SystemClock.uptimeMillis() < deadline) { "Bounded Agent semantic scroll deadline" }
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent workspace owner or destination changed after pin" }
                val window = checkNotNull(snapshot(inst)) { "Lost owned active window while scrolling" }
                check(window.id == expectedWindow && window.area == pin.windowArea) { "Agent scroll window changed" }
                val viewport = select(window, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: error("Missing unique Agent workspace scroll anchor")
                val vp = bounds(viewport)
                check(vp == pin.viewport) { "Agent scroll viewport moved after pin" }
                val matched = select(window, match, actionable)
                // Android may report a viewport-clipped rectangle as contained.
                // Continue bounded owned scrolling until both dimensions are a full touch target.
                if (matched != null && vp.contains(bounds(matched)) && fullTouch(bounds(matched))) {
                    // A fully visible target already exists. If it moves while
                    // confirming stability, never scroll using the earlier node.
                    return checkNotNull(stable(window, matched, vp)) {
                        "Agent target changed while confirming pinned viewport"
                    }
                }
                if (viewport.actionList.none { it.id == action }) break
                // Reacquire the exact pinned surface immediately before each
                // semantic operation, rather than use a previously sampled node.
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent owner or destination changed before semantic scroll" }
                val actionWindow = checkNotNull(snapshot(inst)) { "Lost active owned window before semantic scroll" }
                check(actionWindow.id == expectedWindow && actionWindow.area == pin.windowArea) { "Agent window changed before semantic scroll" }
                val actionViewport = select(actionWindow, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                    ?: error("Missing unique pinned viewport before semantic scroll")
                check(bounds(actionViewport) == pin.viewport && actionViewport.isScrollable &&
                    actionViewport.actionList.any { it.id == action }) { "Pinned Agent scroll control changed before semantic scroll" }
                val before = signature(actionWindow, actionViewport, pin.viewport)
                check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent owner changed immediately before semantic scroll" }
                val activeNow = checkNotNull(inst.uiAutomation.rootInActiveWindow) { "Active window lost immediately before semantic scroll" }
                check(activeNow.windowId == expectedWindow && activeNow.packageName?.toString() == inst.targetContext.packageName) {
                    "Agent active window changed immediately before semantic scroll"
                }
                check(actionViewport.performAction(action)) { "Advertised Agent semantic scroll did not execute" }
                val movementDeadline = minOf(deadline, SystemClock.uptimeMillis() + 2_000)
                var changed = false
                while (SystemClock.uptimeMillis() < movementDeadline) {
                    check(ownsAgentViewport(inst, expectedActivity, expectedVm)) { "Agent workspace owner or destination changed during scroll" }
                    val latest = checkNotNull(snapshot(inst)) { "Lost active owned window after semantic scroll" }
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
        val current = checkNotNull(snapshot(inst)) { "No complete active owned window before tap" }
        check(current.id == target.window) { "Refusing stale control in changed window" }
        val node = select(current, target.match, target.actionable) ?: error("Exact target disappeared before tap")
        target.requiredCompactLabel?.let { label ->
            check(ownsAgentViewport(inst, checkNotNull(fixtureActivity), checkNotNull(fixtureVm)) &&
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
        tap(inst, node, sync)
    }

    private fun clickLabel(inst: Instrumentation, label: String, scroll: Boolean) {
        click(inst, awaitTarget(inst, { exact(it, label) }, actionable = true, scroll = scroll))
    }

    private fun tapTab(inst: Instrumentation, id: String) {
        click(inst, awaitTarget(inst, { it.viewIdResourceName == "silentexec_nav_$id" }, actionable = true, scroll = false))
    }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)


    private fun minimumTouchPx(inst: Instrumentation): Int =
        kotlin.math.ceil(48.0 * inst.targetContext.resources.displayMetrics.density).toInt()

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
        var previous: Pair<Int, Rect>? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val window = snapshot(inst)
            val node = if (window != null && ownsAgentViewport(inst, activity, vm)) {
                compactStartNode(window, label, enabled, min)
            } else null
            val current = if (node != null && window != null) window.id to bounds(node) else null
            if (current != null && current == previous) {
                return Target(current.first, current.second,
                    { it.viewIdResourceName == "silentexec_agent_compact_start" },
                    enabled, minTouchPx = min, requiredCompactLabel = label)
            }
            previous = current
            SystemClock.sleep(120)
        }
        error("Canonical compact Start not uniquely visible with full touch target and expected enabled state")
    }

    private fun awaitInitialCompactSelectors(inst: Instrumentation, labels: List<String>) {
        val activity = checkNotNull(fixtureActivity)
        val vm = checkNotNull(fixtureVm)
        val min = minimumTouchPx(inst)
        val deadline = SystemClock.uptimeMillis() + 12_000
        var previous: Pair<Int, List<Rect>>? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val window = snapshot(inst)
            val current = if (window != null && ownsAgentViewport(inst, activity, vm)) {
                val viewport = select(window, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" }, false)
                val controls = labels.map { label -> select(window, { exact(it, label) }, true) }
                if (viewport != null && controls.all { it != null }) {
                    val rectangles = controls.map { bounds(checkNotNull(it)) }
                    val vp = bounds(viewport)
                    if (rectangles.distinct().size == labels.size && rectangles.all {
                        vp.contains(it) && it.width() >= min && it.height() >= min
                    }) window.id to (listOf(vp) + rectangles) else null
                } else null
            } else null
            if (current != null && current == previous) return
            previous = current
            SystemClock.sleep(120)
        }
        error("Compact model, mode and language controls not initially fully visible")
    }

    private fun checkTouchTarget(activity: MainActivity, target: Target) {
        val min = 48 * activity.resources.displayMetrics.density
        val r = target.area
        assertTrue("Expected a fully visible 48dp target, got $r", r.width() + 2 >= min && r.height() + 2 >= min)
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
