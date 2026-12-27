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
import com.silentexec.android.exec.PlanStep
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.MissionPhaseFixtureGate
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Actual Android agent callbacks with synthetic conversations and a bounded dry-run gate. */
class AgentTraceSessionUiFixtureTest {
    @Test
    fun actualAgentCompletionAndStopRouteOnlyToAdmittedOrigin() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("agentTraceSessionFixture"))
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
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("agent_trace_session_ui", value) })
        val originalSource = settings.inferenceSource
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        var activity: MainActivity? = null
        try {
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
            fun tap(label: String) {
                await("Visible control unavailable: $label") { label in nodes().keys }
                val bounds = checkNotNull(nodes()[label])
                shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
            }
            fun selectSession(id: String) {
                MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java)
                    .apply { isAccessible = true }.invoke(a, id)
            }
            fun deleteSession(id: String) {
                MainActivity::class.java.getDeclaredMethod("deleteChatSession", String::class.java)
                    .apply { isAccessible = true }.invoke(a, id)
            }
            val originMessage = ChatMessage(role = ChatRole.USER, content = "Origin trace fixture")
            val otherMessage = ChatMessage(role = ChatRole.USER, content = "Unrelated trace fixture")
            val otherTrace = TraceItem.UserGoal(text = "Independent synthetic trace")
            val otherPlan = PlanStep("other", "Independent synthetic plan")
            lateinit var originSession: String
            inst.runOnMainSync {
                originSession = vm.chatState.activeSessionId
                // Synthetic ordinary message gives this otherwise fresh Agent
                // conversation a real history row through New Chat's persistence.
                vm.chatState.messages.add(originMessage)
                vm.uiState.traceItems.clear()
                vm.uiState.planSteps.clear()
            }

            val english = MissionPhaseFixtureGate.Hold(AgentPhase.DISPATCH)
            MissionPhaseFixtureGate.hold = english
            inst.runOnMainSync { assertTrue(a.tryStartFloatingAgentGoal("Open Settings")) }
            assertTrue("DISPATCH not reached", english.entered.await(20, TimeUnit.SECONDS))
            await("Preview and Stop not rendered") {
                val labels = nodes().keys
                "Previewing action" in labels && "Stop agent task" in labels && "Preview only" in labels
            }
            assertFalse(nodes().keys.contains("Dispatching action"))
            tap("New Chat")
            await("Visible New Chat did not leave running origin") {
                var switched = false
                inst.runOnMainSync {
                    switched = vm.chatState.activeSessionId != originSession &&
                        vm.uiState.activeSessionId == vm.chatState.activeSessionId &&
                        vm.uiState.runningSessionId == originSession &&
                        vm.uiState.isRunning && vm.chatState.sessions.any { it.id == originSession }
                }
                switched && "Previewing action" !in nodes().keys && "Preview only" !in nodes().keys
            }
            lateinit var otherSession: String
            inst.runOnMainSync {
                otherSession = vm.chatState.activeSessionId
                assertTrue(vm.uiState.traceItems.isEmpty())
                vm.chatState.messages.add(otherMessage)
                vm.uiState.traceItems.add(otherTrace)
                vm.uiState.planSteps.add(otherPlan)
                // The actual drawer delete handler must refuse even while its
                // running origin is inactive. No deletion or trace is added.
                deleteSession(originSession)
                assertTrue(vm.chatState.sessions.any { it.id == originSession })
                assertEquals(otherSession, vm.chatState.activeSessionId)
                assertEquals(listOf(otherTrace), vm.uiState.traceItems.toList())
            }
            mark("visible_new_chat_and_inactive_origin_delete_refused")

            MissionPhaseFixtureGate.hold = null
            english.release.countDown()
            await("Preview did not finish away from origin") {
                var done = false
                inst.runOnMainSync {
                    done = !vm.uiState.isRunning && vm.uiState.currentPhase == null && !vm.agentModelWork.hasOutstandingWork()
                }
                done
            }
            inst.runOnMainSync {
                assertEquals(otherSession, vm.chatState.activeSessionId)
                assertEquals(listOf(otherMessage), vm.chatState.messages.toList())
                assertEquals(listOf(otherTrace), vm.uiState.traceItems.toList())
                assertEquals(listOf(otherPlan), vm.uiState.planSteps.toList())
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            assertFalse(nodes().keys.contains("Previewing action"))
            assertEquals(context.packageName, automation.rootInActiveWindow?.packageName?.toString())
            mark("actual_prepared_action_and_terminal_left_other_chat_unchanged")

            // Return through a visible history row (not direct state mutation).
            tap("Chat History")
            await("Origin history row unavailable") { "Delete conversation: Origin trace fixture" in nodes().keys }
            tap("Origin trace fixture")
            await("Visible history row did not return to origin") {
                var restored = false
                inst.runOnMainSync { restored = vm.chatState.activeSessionId == originSession }
                restored
            }
            inst.runOnMainSync {
                val traces = vm.uiState.traceItems.toList()
                assertEquals("Open Settings", traces.filterIsInstance<TraceItem.UserGoal>().single().text)
                assertTrue(traces.any { it is TraceItem.Observation })
                assertTrue(traces.any { it is TraceItem.Reasoning })
                assertTrue(traces.filterIsInstance<TraceItem.ActionResult>().single().success)
                assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, traces.filterIsInstance<TraceItem.Summary>().single().source)
                assertTrue(traces.none { it is TraceItem.Error })
                assertEquals(listOf(originMessage), vm.chatState.messages.toList())
                assertEquals(originSession, vm.uiState.activeSessionId)
                vm.uiState.isArabic = true
            }
            mark("visible_origin_history_row_restores_real_observation_action_and_single_summary")

            val arabic = MissionPhaseFixtureGate.Hold(AgentPhase.OBSERVING)
            MissionPhaseFixtureGate.hold = arabic
            inst.runOnMainSync { assertTrue(a.tryStartFloatingAgentGoal("افتح الإعدادات")) }
            assertTrue("OBSERVING not reached", arabic.entered.await(20, TimeUnit.SECONDS))
            await("Arabic phase and Stop not rendered") {
                val labels = nodes().keys
                "قراءة الشاشة" in labels && "إيقاف مهمة الوكيل" in labels
            }
            // Exercise the same retained history selection callback directly
            // for the second (bounded Stop) scenario.
            inst.runOnMainSync {
                selectSession(otherSession)
                assertEquals(otherSession, vm.chatState.activeSessionId)
            }
            tap("إيقاف مهمة الوكيل")
            await("Visible Stop did not retire the live origin") {
                var done = false
                inst.runOnMainSync { done = !vm.uiState.isRunning && vm.uiState.currentPhase == null && vm.activeEngine == null }
                done
            }
            inst.runOnMainSync {
                assertEquals(listOf(otherTrace), vm.uiState.traceItems.toList())
                assertEquals(listOf(otherPlan), vm.uiState.planSteps.toList())
                assertEquals(listOf(otherMessage), vm.chatState.messages.toList())
                selectSession(originSession)
                val traces = vm.uiState.traceItems.toList()
                assertEquals(1, traces.filterIsInstance<TraceItem.Summary>().size)
                assertEquals(1, traces.filterIsInstance<TraceItem.Error>().size)
                assertEquals("تم إيقاف المهمة", traces.filterIsInstance<TraceItem.Error>().single().message)
                selectSession(otherSession)
                // Now the explicitly stopped origin may be deleted. Keep its
                // former worker held so any late cancellation can arrive after.
                deleteSession(originSession)
                assertTrue(vm.chatState.sessions.none { it.id == originSession })
                assertEquals(listOf(otherTrace), vm.uiState.traceItems.toList())
                a.cancelAgentLoop() // duplicate Stop must not add another trace
            }
            mark("visible_stop_routes_to_inactive_origin_and_unblocks_explicit_delete")
            MissionPhaseFixtureGate.hold = null
            arabic.release.countDown()
            await("Cancelled worker did not retire") {
                var done = false
                inst.runOnMainSync { done = !vm.agentModelWork.hasOutstandingWork() }
                done
            }
            inst.runOnMainSync {
                assertEquals(otherSession, vm.chatState.activeSessionId)
                assertTrue(vm.chatState.sessions.none { it.id == originSession })
                assertEquals(listOf(otherTrace), vm.uiState.traceItems.toList())
                assertEquals(listOf(otherPlan), vm.uiState.planSteps.toList())
                assertEquals(listOf(otherMessage), vm.chatState.messages.toList())
                assertNull(vm.uiState.currentPhase)
                // Selecting the explicitly deleted origin cannot resurrect it.
                selectSession(originSession)
                assertEquals(otherSession, vm.chatState.activeSessionId)
                assertTrue(vm.chatState.sessions.none { it.id == originSession })
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            assertEquals(context.packageName, automation.rootInActiveWindow?.packageName?.toString())
            mark("late_cancellation_and_duplicate_stop_do_not_recreate_deleted_origin")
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
