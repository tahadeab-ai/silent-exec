package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.view.MotionEvent
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
    fun visibleStopCancelsAnIsolatedInFlightFakeAction() = verifyStop(backgroundFirst = false)

    @Test
    fun activeFixtureReturnsFromHomeAndCanStillBeStopped() = verifyStop(backgroundFirst = true)

    @Test
    fun activityRecreationStopsTaskWithoutReplayingTheNextStep() =
        verifyStop(backgroundFirst = false, recreate = true)

    private fun verifyStop(backgroundFirst: Boolean, recreate: Boolean = false) {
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
                    check(release.await(55, TimeUnit.SECONDS)) { "Fixture was never released" }
                }
                ActionExecutionResult.Success("fixture", verified = true)
            },
            maxSteps = 3,
            settleDelayMs = 0L
        )
        lateinit var vm: SilentExecSessionViewModel
        var replacement: MainActivity? = null
        try {
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.traceItems.clear()
                vm.uiState.traceItems.add(TraceItem.UserGoal(text = "Isolated cancellation fixture"))
                vm.activeEngine = agent
                // This isolated fixture bypasses runAgentGoal; establish the
                // same immutable origin ownership as a normal admitted run.
                assertEquals(vm.chatState.activeSessionId, vm.uiState.activeSessionId)
                vm.uiState.runningSessionId = vm.chatState.activeSessionId
                vm.uiState.isRunning = true
            }
            val run = worker.submit { agent.run("Run the isolated fixture") { events.add(it) } }
            assertTrue("Fake step did not begin", entered.await(8, TimeUnit.SECONDS))
            if (backgroundFirst) {
                android.util.Log.i("StopLifecycleFixture", "moving task to Home")
                shell(inst, "input keyevent KEYCODE_HOME")
                awaitLifecycle(inst, activity, Lifecycle.State.CREATED)
                inst.runOnMainSync {
                    assertTrue("The controlled task should still be in flight while backgrounded", vm.uiState.isRunning)
                    assertTrue(vm.activeEngine === agent)
                }
                val component = "${context.packageName}/${MainActivity::class.java.name}"
                android.util.Log.i("StopLifecycleFixture", "returning to task")
                val launch = shell(inst, "am start -W --activity-reorder-to-front -n $component")
                assertTrue("Could not bring the fixture activity forward", launch.lineSequence().any { it.trim() == "Status: ok" })
                awaitLifecycle(inst, activity, Lifecycle.State.RESUMED)
                inst.runOnMainSync {
                    assertTrue("Expected the same ViewModel after return", ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] === vm)
                    assertTrue("Active task identity did not survive return", vm.activeEngine === agent && vm.uiState.isRunning)
                    assertEquals("Isolated cancellation fixture", vm.uiState.traceItems.filterIsInstance<TraceItem.UserGoal>().single().text)
                }
            }
            if (recreate) {
                inst.runOnMainSync {
                    vm.uiState.isArabic = false
                    activity.recreate()
                }
                val recreated = awaitReplacement(inst, activity)
                replacement = recreated
                inst.runOnMainSync {
                    assertTrue("Expected retained session",
                        ViewModelProvider(recreated)[SilentExecSessionViewModel::class.java] === vm)
                    assertTrue(vm.uiState.traceItems.filterIsInstance<TraceItem.Error>().any {
                        it.message.contains("screen was recreated")
                    })
                }
            } else {
                android.util.Log.i("StopLifecycleFixture", "looking for visible Stop")
                clickGlobalStop(inst, context.packageName)
                val deadline = SystemClock.uptimeMillis() + 5_000L
                var stopped = false
                while (!stopped && SystemClock.uptimeMillis() < deadline) {
                    inst.runOnMainSync { stopped = !vm.uiState.isRunning && vm.activeEngine == null }
                    if (!stopped) SystemClock.sleep(50)
                }
                assertTrue("Tapping the visible Stop control did not cancel the fixture", stopped)
            }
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
            inst.runOnMainSync { (replacement ?: activity).finish() }
        }
    }

    private fun awaitReplacement(inst: Instrumentation, original: MainActivity): MainActivity {
        val deadline = SystemClock.uptimeMillis() + 12_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var current: MainActivity? = null
            inst.runOnMainSync {
                current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it !== original }
            }
            current?.let { return it }
            SystemClock.sleep(100)
        }
        error("No recreated SilentExec activity became visible")
    }

    private fun shell(inst: Instrumentation, command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun awaitLifecycle(inst: Instrumentation, activity: MainActivity, expected: Lifecycle.State) {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        var actual = Lifecycle.State.INITIALIZED
        while (SystemClock.uptimeMillis() < deadline) {
            inst.runOnMainSync { actual = activity.lifecycle.currentState }
            if (actual == expected) return
            SystemClock.sleep(100)
        }
        assertEquals("Unexpected fixture activity lifecycle", expected, actual)
    }

    private fun clickGlobalStop(instrumentation: Instrumentation, packageName: String) {
        val ui = instrumentation.uiAutomation
        val targets = setOf("Stop agent task", "إيقاف مهمة الوكيل")
        val end = SystemClock.uptimeMillis() + 15_000L
        var lastPackage = "<no active window>"
        var matchedLabel = false
        // The running fixture has a continuous progress animation; poll its visible Stop target.
        while (SystemClock.uptimeMillis() < end) {
            val root = ui.rootInActiveWindow
            if (root != null) {
                lastPackage = root.packageName?.toString() ?: "<unknown>"
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    val labelMatches = node.text?.toString() in targets ||
                        node.contentDescription?.toString() in targets
                    if (labelMatches && node.packageName?.toString() == packageName) {
                        matchedLabel = true
                        val bounds = Rect()
                        node.getBoundsInScreen(bounds)
                        if (node.isVisibleToUser && !bounds.isEmpty) {
                            // Tap the rendered control even when Compose exposes the label as a non-clickable child.
                            val now = SystemClock.uptimeMillis()
                            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                                try {
                                    ui.injectInputEvent(event, true)
                                } finally {
                                    event.recycle()
                                }
                            }
                            return
                        }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
                }
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("Stop was not visible in SilentExec (active package=$lastPackage, label matched=$matchedLabel)")
    }
}
