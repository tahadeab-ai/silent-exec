package com.silentexec.android

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.MissionPhaseFixtureGate
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Real production phase callback and card on disposable CI emulator, with bounded worker delay. */
class MissionPhaseRealUiFixtureTest {
    @Test
    fun realPreviewStagesAreBilingualAndStopClearsPhaseWithoutStaleResult() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("missionPhaseFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val service = ComponentName(context, SilentExecAccessibilityService::class.java)
        fun shell(command: String): String = automation.executeShellCommand(command).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val services = shell("settings get secure enabled_accessibility_services")
        val enabled = shell("settings get secure accessibility_enabled")
        assertTrue(services in listOf("", "null"))
        assertTrue(enabled in listOf("", "null", "0", "1"))
        fun await(description: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(description)
        }
        fun nodes(): Map<String, Rect> {
            val result = mutableMapOf<String, Rect>()
            val root = automation.rootInActiveWindow ?: return result
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            pending.add(root)
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node.isVisibleToUser && node.packageName?.toString() == context.packageName) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (!bounds.isEmpty) {
                        node.text?.toString()?.let { result[it] = bounds }
                        node.contentDescription?.toString()?.let { result[it] = bounds }
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let(pending::add)
            }
            return result
        }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("mission_phase_ui", value) })
        fun screenshot(name: String) {
            SystemClock.sleep(350)
            val bitmap = checkNotNull(automation.takeScreenshot())
            try {
                assertEquals(480, bitmap.width)
                assertEquals(800, bitmap.height)
                var sum = 0L
                var count = 0
                for (y in 35 until bitmap.height - 35 step 16) for (x in 8 until bitmap.width - 8 step 16) {
                    val px = bitmap.getPixel(x,y)
                    sum += (android.graphics.Color.red(px)*299 + android.graphics.Color.green(px)*587 + android.graphics.Color.blue(px)*114)/1000
                    count++
                }
                val mean = (sum/count).toInt()
                check(mean in 1..127)
                java.io.File(context.filesDir, "gallery-$name.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
                }
                inst.sendStatus(2, Bundle().apply { putString("gallery", "$name mean=$mean") })
            } finally { bitmap.recycle() }
        }
        val originalSource = settings.inferenceSource
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        var activity: MainActivity? = null
        try {
            settings.themeMode = com.silentexec.android.core.ThemeMode.DARK
            settings.language = "en"
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.DRY_RUN
            settings.fastRouterEnabled = true
            settings.onboardingReadinessShown = true
            val a = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = a
            shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            await("Accessibility unavailable") { SilentExecAccessibilityService.get() != null }
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(a)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.chooseComposerMode(true)
                vm.uiState.executionMode = ExecutionMode.DRY_RUN
                vm.uiState.isArabic = false
            }
            await("Host screen not observed") {
                var observed = false
                inst.runOnMainSync { observed = SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName == context.packageName }
                observed
            }
            await("Chat history not hydrated") {
                var ready = false
                inst.runOnMainSync { ready = vm.chatState.historyLoaded }
                ready
            }
            lateinit var originSession: String
            inst.runOnMainSync { originSession = vm.chatState.activeSessionId }
            val english = MissionPhaseFixtureGate.Hold(AgentPhase.DISPATCH)
            MissionPhaseFixtureGate.hold = english
            inst.runOnMainSync { assertTrue(a.tryStartFloatingAgentGoal("Open Settings")) }
            assertTrue("DISPATCH not reached", english.entered.await(20, TimeUnit.SECONDS))
            await("English preview phase and Stop not rendered") {
                val labels = nodes().keys
                "Previewing action" in labels && "Stop agent task" in labels && "Preview only" in labels
            }
            assertFalse(nodes().keys.contains("Dispatching action"))
            assertTrue(nodes().keys.none { it.matches(Regex("[0-9]+%")) })
            screenshot("en-dark-phase-preview")
            mark("english_actual_dispatch_preview_stage")
            // Leave the originating conversation through its actual visible New Chat action
            // while the admitted worker is deliberately held at DISPATCH.
            await("New Chat unavailable during phase") { "New Chat" in nodes().keys }
            val newChat = checkNotNull(nodes()["New Chat"])
            shell("input tap ${newChat.centerX()} ${newChat.centerY()}")
            await("New Chat did not switch away from active mission") {
                var switched = false
                inst.runOnMainSync {
                    switched = vm.chatState.activeSessionId != originSession &&
                        vm.uiState.activeSessionId == vm.chatState.activeSessionId &&
                        vm.uiState.runningSessionId == originSession &&
                        vm.uiState.isRunning && vm.uiState.currentPhase == AgentPhase.DISPATCH
                }
                switched && "Previewing action" !in nodes().keys && "Preview only" !in nodes().keys
            }
            mark("actual_new_chat_hides_phase_of_running_origin")
            // The origin is intentionally a fixture-only empty chat, so it has no
            // history row. Return via the same retained session owner used by
            // history selection; no synthetic phase assignment or worker replay.
            inst.runOnMainSync {
                vm.chatState.activeSessionId = originSession
                vm.uiState.switchSession(originSession)
            }
            await("Original conversation did not restore its actual phase") {
                val labels = nodes().keys
                "Previewing action" in labels && "Stop agent task" in labels && "Preview only" in labels
            }
            mark("returning_to_origin_restores_existing_phase")

            MissionPhaseFixtureGate.hold = null
            english.release.countDown()
            await("Preview did not finish and retire") {
                var done = false
                inst.runOnMainSync {
                    done = !vm.uiState.isRunning && vm.uiState.currentPhase == null && !vm.agentModelWork.hasOutstandingWork()
                }
                done
            }
            inst.runOnMainSync {
                assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, vm.uiState.traceItems.filterIsInstance<TraceItem.Summary>().single().source)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
                vm.uiState.isArabic = true
                vm.uiState.traceItems.clear()
            }
            await("English phase remains after completion") { "Previewing action" !in nodes().keys }
            assertEquals(context.packageName, automation.rootInActiveWindow?.packageName?.toString())
            val arabic = MissionPhaseFixtureGate.Hold(AgentPhase.OBSERVING)
            MissionPhaseFixtureGate.hold = arabic
            inst.runOnMainSync { assertTrue(a.tryStartFloatingAgentGoal("افتح الإعدادات")) }
            assertTrue("OBSERVING not reached", arabic.entered.await(20, TimeUnit.SECONDS))
            await("Arabic phase and Stop not rendered") {
                val labels = nodes().keys
                "قراءة الشاشة" in labels && "إيقاف مهمة الوكيل" in labels
            }
            screenshot("ar-dark-phase-observing")
            val stop = checkNotNull(nodes()["إيقاف مهمة الوكيل"])
            shell("input tap ${stop.centerX()} ${stop.centerY()}")
            await("Visible Stop did not clear stage") {
                var done = false
                inst.runOnMainSync { done = !vm.uiState.isRunning && vm.uiState.currentPhase == null }
                done
            }
            MissionPhaseFixtureGate.hold = null
            arabic.release.countDown()
            await("Worker did not retire") {
                var done = false
                inst.runOnMainSync { done = !vm.agentModelWork.hasOutstandingWork() }
                done
            }
            inst.runOnMainSync {
                assertNull(vm.uiState.currentPhase)
                assertTrue(vm.uiState.traceItems.none { it is TraceItem.Summary })
                assertTrue(vm.uiState.traceItems.any { it is TraceItem.Error })
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            await("Arabic phase remains after Stop") { "قراءة الشاشة" !in nodes().keys }
            assertEquals(context.packageName, automation.rootInActiveWindow?.packageName?.toString())
            mark("arabic_real_observation_stop_no_stale_phase_or_summary")
        } finally {
            MissionPhaseFixtureGate.hold?.release?.countDown()
            MissionPhaseFixtureGate.hold = null
            settings.inferenceSource = originalSource
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
            if (services.isBlank() || services == "null") shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services $services")
            if (enabled.isBlank() || enabled == "null") shell("settings delete secure accessibility_enabled")
            else shell("settings put secure accessibility_enabled $enabled")
            inst.runOnMainSync { activity?.finish() }
        }
    }
}
