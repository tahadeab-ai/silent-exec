package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStopButtonTest {
    @Test
    fun visibleStopCancelsAnIsolatedInFlightFakeAction() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertNull(SilentExecAccessibilityService.get())
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        var turns = 0
        val agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("isolated.fixture", emptyList()) },
            customDecider = {
                when (++turns) {
                    1 -> """{"action":"ui_back","platform":"android","confidence":1.0}"""
                    2 -> """{"action":"reply","target":"second fixture step","platform":"android","confidence":1.0}"""
                    else -> error("Unexpected extra decision")
                }
            },
            verifiedPerformer = { command, _ ->
                actions.add(command.action)
                if (actions.size == 1) {
                    entered.countDown()
                    check(release.await(35, TimeUnit.SECONDS)) { "Fixture was never released" }
                }
                ActionExecutionResult.Success("fixture", verified = true)
            },
            maxSteps = 3,
            settleDelayMs = 0L
        )
        lateinit var vm: SilentExecSessionViewModel
        try {
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.traceItems.clear()
                vm.uiState.traceItems.add(TraceItem.UserGoal(text = "Isolated cancellation fixture"))
                vm.activeEngine = agent
                vm.uiState.isRunning = true
            }
            val run = worker.submit { agent.run("Run the isolated fixture") { events.add(it) } }
            assertTrue("Fake step did not begin", entered.await(8, TimeUnit.SECONDS))
            clickGlobalStop(inst, context.packageName)
            inst.runOnMainSync {
                assertFalse("Stop did not leave the running state", vm.uiState.isRunning)
                assertNull(vm.activeEngine)
                assertEquals(1, vm.uiState.traceItems.filterIsInstance<TraceItem.Error>().size)
                assertTrue(vm.uiState.traceItems.none { it is TraceItem.Summary })
            }
            release.countDown()
            run.get(8, TimeUnit.SECONDS)
            assertEquals(listOf(ActionType.UI_BACK), actions)
            assertEquals(1, turns)
            assertEquals(AgentTraceEvent.Cancelled, events.last())
            assertTrue(events.none { it is AgentTraceEvent.Finished })
            assertNull(SilentExecAccessibilityService.get())
        } finally {
            release.countDown()
            worker.shutdownNow()
            inst.runOnMainSync { activity.finish() }
        }
    }

    private fun clickGlobalStop(instrumentation: Instrumentation, packageName: String) {
        val ui = instrumentation.uiAutomation
        val targets = setOf("Stop agent task", "إيقاف مهمة الوكيل")
        val end = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < end) {
            val root = ui.rootInActiveWindow
            if (root != null && root.packageName?.toString() == packageName) {
                for (text in targets) {
                    val hits = root.findAccessibilityNodeInfosByText(text)
                    for (hit in hits) {
                        if (hit.text?.toString() != text && hit.contentDescription?.toString() != text) continue
                        var node: AccessibilityNodeInfo? = hit
                        repeat(6) {
                            val current = node ?: return@repeat
                            if (current.isEnabled && current.isVisibleToUser && current.isClickable &&
                                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                            node = current.parent
                        }
                    }
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("The global Stop button could not be clicked in SilentExec")
    }
}
