package com.silentexec.android

import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.TraceItem
import com.silentexec.android.ui.components.LiveAgentMissionCard
import com.silentexec.android.ui.components.VoiceModeOverlay
import com.silentexec.android.ui.theme.SilentExecTheme
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.ArrayDeque

/**
 * Actual product UI gallery on a disposable offline emulator. Only app-owned
 * synthetic display state is seeded; no model, action, cloud request or update is run.
 */
class FinalAndroidGalleryUiTest {
    @Test fun captureActualLocalizedProductGallery() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(ctx.packageName == "com.silentexec.android.debug" && args.getString("finalGallery") == "true")
        val language = checkNotNull(args.getString("galleryLanguage")).also { check(it == "en" || it == "ar") }
        val appearance = checkNotNull(args.getString("galleryTheme")).also { check(it == "light" || it == "dark") }
        val ar = language == "ar"
        val theme = if (appearance == "dark") ThemeMode.DARK else ThemeMode.LIGHT
        val connectivity = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertNull("Gallery requires offline emulator", connectivity.activeNetwork)
        val settings = AppSettings(ctx)
        check(settings.activeModelFile.isBlank())
        settings.language = language
        settings.themeMode = theme
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.onboardingReadinessShown = true
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }

        fun nodes(): List<AccessibilityNodeInfo> {
            val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != ctx.packageName) return emptyList()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val found = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty() && found.size < 512) {
                val node = queue.removeFirst()
                found += node
                for (i in 0 until node.childCount.coerceAtMost(64)) node.getChild(i)?.let(queue::addLast)
            }
            return found
        }
        fun visible(label: String): Boolean = nodes().any { n ->
            n.isVisibleToUser && n.packageName?.toString() == ctx.packageName &&
                listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).any { it.contains(label) }
        }
        fun waitFor(label: String) {
            val end = SystemClock.uptimeMillis() + 15_000
            while (!visible(label) && SystemClock.uptimeMillis() < end) SystemClock.sleep(100)
            check(visible(label)) { "Missing gallery anchor: " + label }
        }

        val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        lateinit var vm: SilentExecSessionViewModel
        try {
            awaitUiFixtureOwner(inst, activity)
            inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
            val ownerDeadline = SystemClock.uptimeMillis() + 20_000
            while (!vm.hasRuntimeAdmission() && SystemClock.uptimeMillis() < ownerDeadline) SystemClock.sleep(100)
            assertTrue(vm.hasRuntimeAdmission())
            val historyDeadline = SystemClock.uptimeMillis() + 20_000
            while (!vm.chatState.historyLoaded && SystemClock.uptimeMillis() < historyDeadline) SystemClock.sleep(100)
            assertTrue(vm.chatState.historyLoaded)
            fun tapLabel(label: String) {
                waitFor(label)
                val node = nodes().first { n -> n.isVisibleToUser && listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).any { it == label } }
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                check(!bounds.isEmpty)
                val fd = inst.uiAutomation.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}")
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
            }
            fun idle() = inst.runOnMainSync {
                assertEquals(ar, vm.uiState.isArabic)
                assertEquals(theme, vm.uiState.themeMode)
                assertEquals(language, activity.resources.configuration.locales[0].language)
                assertEquals(if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR,
                    activity.resources.configuration.layoutDirection)
                assertFalse(vm.uiState.isRunning)
                assertFalse(vm.chatState.isStreaming)
                assertFalse(vm.chatState.isModelLoading)
                assertFalse(vm.uiState.showPermissionsHub)
                assertNull(vm.activeEngine)
                assertNull(vm.activeAgentJob)
                assertNull(vm.activeChatJob)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            fun capture(screen: String, vararg anchors: String) {
                anchors.forEach(::waitFor)
                inst.waitForIdleSync()
                SystemClock.sleep(350)
                idle()
                check(anchors.all(::visible)) { "Gallery anchors changed before capture: " + screen }
                assertNull(connectivity.activeNetwork)
                val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
                try {
                    assertEquals(480, bitmap.width)
                    assertEquals(800, bitmap.height)
                    var sum = 0L
                    var count = 0
                    for (y in 35 until bitmap.height - 35 step 16) {
                        for (x in 8 until bitmap.width - 8 step 16) {
                            val px = bitmap.getPixel(x, y)
                            sum += (android.graphics.Color.red(px) * 299 +
                                android.graphics.Color.green(px) * 587 +
                                android.graphics.Color.blue(px) * 114) / 1000
                            count++
                        }
                    }
                    val mean = (sum / count).toInt()
                    // Grossly wrong theme or blank layout must not escape as a gallery artifact.
                    check(if (appearance == "dark") mean < 128 else mean > 128) { "Unexpected theme luminance: " + mean }
                    val file = File(ctx.filesDir, "gallery-$language-$appearance-$screen.png")
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    inst.sendStatus(2, Bundle().apply { putString("gallery", "$language-$appearance-$screen mean=$mean") })
                } finally {
                    bitmap.recycle()
                }
            }

            inst.runOnMainSync {
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                vm.chatState.messages.clear()
                vm.chatState.pendingAttachments.clear()
                vm.chatState.composerText = ""
            }
            capture("home", if (ar) "محادثة SilentExec" else "SilentExec Chat",
                if (ar) "تلخيص ملف PDF" else "Summarize a PDF")

            val demoPrompt = if (ar) "مثال توضيحي: ما فائدة التشغيل المحلي؟" else "Demo: why run AI locally?"
            val demoReply = if (ar) "رد توضيحي فقط: يمكن معالجة البيانات على الجهاز دون إرسالها إلى مزود خارجي." else
                "Illustrative response only: processing stays on the device instead of being sent to an external provider."
            inst.runOnMainSync {
                vm.chatState.messages.add(ChatMessage(role = ChatRole.USER, content = demoPrompt))
                vm.chatState.messages.add(ChatMessage(role = ChatRole.ASSISTANT, content = demoReply))
            }
            capture("chat", demoPrompt, demoReply)
            tapLabel(if (ar) "محادثة جديدة" else "New Chat")
            waitFor(if (ar) "محادثة SilentExec" else "SilentExec Chat")
            inst.runOnMainSync {
                assertTrue(vm.chatState.messages.isEmpty())
                assertTrue(vm.chatState.sessions.any { session -> session.messages.any { it.content == demoPrompt } })
            }
            tapLabel(if (ar) "سجل المحادثات" else "Chat History")
            capture("history", demoPrompt, if (ar) "+ محادثة جديدة" else "+ New Chat")
            tapLabel(if (ar) "+ محادثة جديدة" else "+ New Chat")
            waitFor(if (ar) "محادثة SilentExec" else "SilentExec Chat")

            val agentDraft = if (ar) "مسودة مثال: افتح الإعدادات" else "Demo draft: Open Settings"
            inst.runOnMainSync {
                vm.chatState.messages.clear()
                vm.chatState.isAgentMode = true
                vm.chatState.composerText = agentDraft
                vm.uiState.activeTab = AgentTab.AGENT
            }
            capture("agent-draft", agentDraft, if (ar) "التبديل إلى وضع المحادثة" else "Switch to Chat mode")
            inst.runOnMainSync {
                vm.chatState.composerText = ""
                vm.chatState.isAgentMode = false
                vm.uiState.activeTab = AgentTab.MODELS
            }
            capture("models", if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models")
            inst.runOnMainSync { vm.uiState.activeTab = AgentTab.SETTINGS }
            capture("settings", if (ar) "وضع الوكيل" else "Agent mode")
            val updateLabel = if (ar) "فحص التحديث" else "Check Update"
            val autoLabel = if (ar) "فحص تلقائي على Wi-Fi غير محدود" else "Automatic check on unmetered Wi-Fi"
            val versionLabel = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            val otaAnchors = listOf(updateLabel, autoLabel, versionLabel)
            val otaHeading = if (ar) "اللغة والمظهر والتحديثات" else "Language, Theme & Updates"
            // LazyColumn scroll semantics can report no forward action at a
            // boundary, or an unrelated scroll node may reject that action.
            // Search with bounded real vertical gestures, never click a
            // settings control or fabricate a visible label.
            fun settingsSnapshot(): String = nodes().filter { it.isVisibleToUser }
                .map { n ->
                    val bounds = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                    "${n.text}|${n.contentDescription}|${bounds.flattenToString()}"
                }.joinToString("\n")
            fun scrollSettings(forward: Boolean, short: Boolean) {
                val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                val before = settingsSnapshot()
                if (!short) {
                    for (node in nodes().filter { n -> n.isVisibleToUser && n.isScrollable &&
                        n.actionList.any { it.id == action } }) {
                        if (node.performAction(action)) {
                            SystemClock.sleep(350)
                            if (otaAnchors.all(::visible) || settingsSnapshot() != before) return
                        }
                    }
                }
                // Use the actual settings viewport, or the active app window
                // if LazyColumn's scroll node is not currently exposed.
                val candidates = nodes()
                check(candidates.isNotEmpty()) { "Settings window not active" }
                val viewport = candidates.filter { it.isVisibleToUser && it.isScrollable }
                    .map { n -> android.graphics.Rect().also { n.getBoundsInScreen(it) } }
                    .filter { it.width() >= 200 && it.height() >= 250 }
                    .maxByOrNull { it.width() * it.height() }
                    ?: android.graphics.Rect().also { candidates.first().getBoundsInScreen(it) }
                check(viewport.width() >= 200 && viewport.height() >= 250)
                val x = viewport.left + viewport.width() * 0.15f
                val center = viewport.top + viewport.height() * 0.5f
                val travel = if (short) viewport.height() * 0.17f else viewport.height() * 0.52f
                val y0 = center + if (forward) travel / 2f else -travel / 2f
                val y1 = center - if (forward) travel / 2f else -travel / 2f
                val down = SystemClock.uptimeMillis()
                fun touch(kind: Int, y: Float) {
                    val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, x, y, 0)
                    try {
                        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        check(inst.uiAutomation.injectInputEvent(event, true)) { "Settings swipe injection failed" }
                    } finally { event.recycle() }
                }
                touch(android.view.MotionEvent.ACTION_DOWN, y0)
                for (i in 1..12) {
                    SystemClock.sleep(20)
                    touch(android.view.MotionEvent.ACTION_MOVE, y0 + (y1 - y0) * i / 12f)
                }
                touch(android.view.MotionEvent.ACTION_UP, y1)
                SystemClock.sleep(400)
            }
            for (attempt in 0 until 28) {
                if (otaAnchors.all(::visible)) break
                val topVisible = visible(updateLabel) || visible(versionLabel)
                val bottomVisible = visible(autoLabel)
                val near = topVisible || bottomVisible || visible(otaHeading)
                val forward = when {
                    bottomVisible && !topVisible -> false
                    topVisible && !bottomVisible -> true
                    topVisible && bottomVisible -> attempt % 2 == 0
                    visible(otaHeading) -> true
                    else -> attempt < 16
                }
                scrollSettings(forward, near)
                inst.runOnMainSync {
                    assertFalse(vm.uiState.isCheckingUpdate)
                    assertFalse(vm.uiState.autoUpdateDiscovery)
                    assertNull(vm.uiState.updateDownloadProgress)
                    assertNull(vm.uiState.availableRelease)
                    assertFalse(vm.uiState.updateReady)
                }
            }
            check(otaAnchors.all(::visible)) {
                "Cannot reach actual OTA settings card; missing anchors: " + otaAnchors.filterNot(::visible)
            }
            capture("ota", updateLabel, autoLabel, versionLabel)
        } finally {
            inst.runOnMainSync {
                runCatching {
                    vm.chatState.messages.clear()
                    vm.chatState.composerText = ""
                }
                activity.finish()
            }
        }
    }

    @Test fun captureLocalizedVoiceAndMissionComponents() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(ctx.packageName == "com.silentexec.android.debug" && args.getString("finalGallery") == "true")
        val language = checkNotNull(args.getString("galleryLanguage")).also { check(it == "en" || it == "ar") }
        val appearance = checkNotNull(args.getString("galleryTheme")).also { check(it == "light" || it == "dark") }
        val ar = language == "ar"
        val theme = if (appearance == "dark") ThemeMode.DARK else ThemeMode.LIGHT
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        check(network.activeNetwork == null)
        val settings = AppSettings(ctx)
        check(settings.activeModelFile.isBlank())
        settings.language = language
        settings.themeMode = theme
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.onboardingReadinessShown = true
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }
        val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        var controller: VoiceController? = null
        try {
            awaitUiFixtureOwner(inst, activity)
            assertEquals(language, activity.resources.configuration.locales[0].language)
            assertEquals(if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR,
                activity.resources.configuration.layoutDirection)
            fun nodes(): List<AccessibilityNodeInfo> {
                val first = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
                if (first.packageName?.toString() != ctx.packageName) return emptyList()
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val found = mutableListOf<AccessibilityNodeInfo>()
                queue.add(first)
                while (queue.isNotEmpty() && found.size < 512) {
                    val n = queue.removeFirst()
                    if (n.isVisibleToUser && n.packageName?.toString() == ctx.packageName) found += n
                    for (i in 0 until n.childCount.coerceAtMost(64)) n.getChild(i)?.let(queue::addLast)
                }
                return found
            }
            fun visible(label: String) = nodes().any { n ->
                listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).any { it.contains(label) }
            }
            fun capture(screen: String, vararg labels: String) {
                val deadline = SystemClock.uptimeMillis() + 20_000
                while (!labels.all(::visible) && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
                check(labels.all(::visible)) { "Missing component anchors: " + labels.filterNot(::visible) }
                inst.waitForIdleSync()
                SystemClock.sleep(350)
                check(labels.all(::visible))
                check(network.activeNetwork == null)
                val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
                try {
                    assertEquals(480, bitmap.width)
                    assertEquals(800, bitmap.height)
                    val file = File(ctx.filesDir, "gallery-$language-$appearance-$screen.png")
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    inst.sendStatus(2, Bundle().apply { putString("gallery_component", "$language-$appearance-$screen") })
                } finally { bitmap.recycle() }
            }
            inst.runOnMainSync {
                val vc = VoiceController(activity) { error("Unexpected voice callback") }
                controller = vc
                vc.state.recognitionAvailability = LocalRecognitionAvailability.PROVIDER_UNAVAILABLE
                activity.setContent {
                    SilentExecTheme(theme, ar) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            VoiceModeOverlay(vc, ar) {}
                        }
                    }
                }
            }
            capture("voice-unavailable", if (ar) "الإملاء المحلي غير متاح" else "Offline dictation unavailable",
                if (ar) "إغلاق" else "Close", if (ar) "تحدث" else "Speak")
            val micName = if (ar) "تحدث" else "Speak"
            val mic = nodes().first { it.text?.toString() == micName || it.contentDescription?.toString() == micName }
            check(generateSequence(mic) { it.parent }.none { it.isClickable && it.isEnabled })
            val vc = checkNotNull(controller)
            inst.runOnMainSync {
                vc.state.recognitionAvailability = LocalRecognitionAvailability.AVAILABLE
                vc.state.phase = VoicePhase.LISTENING
                vc.state.liveTranscript = if (ar) "نص صوتي توضيحي فقط. ".repeat(12) else "Illustrative transcript only. ".repeat(12)
            }
            capture("voice-transcript", if (ar) "أستمع إليك..." else "Listening...",
                if (ar) "إغلاق" else "Close", if (ar) "إيقاف" else "Stop")
            inst.runOnMainSync {
                vc.destroy()
                controller = null
                val state = AgentUiState().apply {
                    isArabic = ar
                    isRunning = true
                    executionMode = ExecutionMode.DRY_RUN
                    traceItems.add(TraceItem.UserGoal(text = if (ar) "مثال توضيحي: افتح الإعدادات" else "Illustrative goal: open Settings"))
                }
                activity.setContent {
                    SilentExecTheme(theme, ar) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Box(Modifier.statusBarsPadding().padding(16.dp)) {
                                LiveAgentMissionCard(state)
                            }
                        }
                    }
                }
            }
            capture("agent-preview-component", if (ar) "معاينة فقط" else "Preview only",
                if (ar) "مثال توضيحي: افتح الإعدادات" else "Illustrative goal: open Settings")
        } finally {
            inst.runOnMainSync { controller?.destroy(); activity.finish() }
        }
    }
}
