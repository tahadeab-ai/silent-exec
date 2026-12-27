package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TakeOverPromptState
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tests the real Activity, production event handler, shell and dialog against
 * a synthetic pending action. No inference, screen permission, overlay grant or
 * action performer is used. Policy classification is deliberately not simulated.
 */
class ForegroundAgentApprovalFixtureTest {
    @Test
    fun foregroundApprovalShowsAndResolvesExistingPromptExactlyOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        assertNull(SilentExecAccessibilityService.get())
        assertFalse("No overlay permission in this fixture", Settings.canDrawOverlays(ctx))
        val handler = MainActivity::class.java.getDeclaredMethod(
            "handleAgentEvent", AgentOrchestrator::class.java, String::class.java, AgentTraceEvent::class.java
        ).apply { isAccessible = true }

        val captureEvidence = InstrumentationRegistry.getArguments().getString("captureUiEvidence") == "true"
        for (arabic in listOf(false, true)) {
            val lang = if (arabic) "ar" else "en"
            val theme = if (arabic) ThemeMode.DARK else ThemeMode.LIGHT
            withFixtureLocaleAndEvidenceTheme(inst, lang, theme, captureEvidence) {
                AppSettings(ctx).onboardingReadinessShown = true
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                lateinit var vm: SilentExecSessionViewModel
                try {
                    awaitUiFixtureOwner(inst, activity)
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        assertEquals(lang, activity.resources.configuration.locales[0].language)
                        assertEquals(arabic, vm.uiState.isArabic)
                        if (captureEvidence) assertEquals(theme, vm.uiState.themeMode)
                    }
                    val title = if (arabic) "تأكيد أو تولي التحكم" else "Approve or Take Over"
                    val approve = if (arabic) "الموافقة على الإجراء" else "Approve action"
                    val takeOver = if (arabic) "تولي التحكم" else "Take Over"
                    val cancel = if (arabic) "إلغاء" else "Cancel"
                    for (kind in listOf("approve", "cancel", "back", "takeover")) {
                        val target = "Synthetic pending action $kind $lang"
                        val responses = mutableListOf<Boolean>()
                        val engine = AgentOrchestrator(
                            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
                            observer = ScreenObserver { ScreenObservation("isolated.fixture", emptyList()) },
                            customDecider = { error("No model may run in the confirmation fixture") },
                            verifiedPerformer = { _, _ -> error("No action may execute in the confirmation fixture") }
                        )
                        lateinit var pending: TakeOverPromptState
                        inst.runOnMainSync {
                            assertNull(vm.activeEngine)
                            assertEquals(vm.chatState.activeSessionId, vm.uiState.activeSessionId)
                            val origin = vm.chatState.activeSessionId
                            vm.uiState.activeTab = if (kind == "cancel") AgentTab.SETTINGS else AgentTab.CHAT
                            vm.uiState.showPermissionsHub = false
                            vm.uiState.traceItems.clear()
                            vm.uiState.traceItems.add(TraceItem.UserGoal(text = "Synthetic approval fixture"))
                            vm.activeEngine = engine
                            vm.uiState.runningSessionId = origin
                            vm.uiState.isRunning = true
                            handler.invoke(activity, engine, origin, AgentTraceEvent.ConfirmRequired(
                                step = 1,
                                command = ActionCommand(action = ActionType.REPLY, target = target, confidence = 1.0),
                                reason = "Isolated confirmation fixture",
                                respond = { approved -> responses.add(approved) }
                            ))
                            pending = checkNotNull(vm.uiState.activeTakeOverPrompt)
                        }
                        awaitLabel(inst, ctx.packageName, title)
                        awaitLabel(inst, ctx.packageName, target, contains = true)
                        action(inst, ctx.packageName, approve)
                        action(inst, ctx.packageName, takeOver)
                        action(inst, ctx.packageName, cancel)
                        inst.runOnMainSync { assertTrue("Showing a prompt must not decide it", responses.isEmpty()) }

                        if (kind == "approve") {
                            if (captureEvidence) {
                                // Capture only the isolated synthetic pending prompt before any decision.
                                inst.waitForIdleSync()
                                SystemClock.sleep(400)
                                awaitLabel(inst, ctx.packageName, title)
                                awaitLabel(inst, ctx.packageName, target, contains = true)
                                action(inst, ctx.packageName, approve)
                                action(inst, ctx.packageName, takeOver)
                                action(inst, ctx.packageName, cancel)
                                inst.runOnMainSync {
                                    assertSame(pending, vm.uiState.activeTakeOverPrompt)
                                    assertTrue(responses.isEmpty())
                                }
                                capturePendingApproval(inst, lang, if (arabic) "dark" else "light")
                            }
                            shell(inst, "input keyevent KEYCODE_HOME")
                            waitState(inst, "Activity did not leave foreground") {
                                !ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity)
                            }
                            inst.runOnMainSync {
                                assertSame(pending, vm.uiState.activeTakeOverPrompt)
                                assertTrue("Leaving foreground must not resolve pending action", responses.isEmpty())
                            }
                            val component = "${ctx.packageName}/${MainActivity::class.java.name}"
                            val launch = shell(inst, "am start -W --activity-reorder-to-front -n $component")
                            assertTrue(launch.lineSequence().any { it.trim() == "Status: ok" })
                            awaitUiFixtureOwner(inst, activity)
                            awaitLabel(inst, ctx.packageName, title)
                            inst.runOnMainSync {
                                assertSame(pending, vm.uiState.activeTakeOverPrompt)
                                assertTrue("Returning to foreground must not approve automatically", responses.isEmpty())
                            }
                        }

                        when (kind) {
                            "approve" -> tap(inst, action(inst, ctx.packageName, approve))
                            "cancel" -> tap(inst, action(inst, ctx.packageName, cancel))
                            "back" -> inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                            "takeover" -> tap(inst, action(inst, ctx.packageName, takeOver))
                        }
                        waitState(inst, "Pending action was not resolved: $kind $lang") {
                            vm.uiState.activeTakeOverPrompt == null && responses.size == 1
                        }
                        inst.runOnMainSync {
                            assertEquals(listOf(kind == "approve"), responses)
                            // A delayed original approval cannot resolve this event twice.
                            pending.onApprove()
                            assertEquals(listOf(kind == "approve"), responses)
                            if (kind == "takeover") {
                                assertNull(vm.activeEngine)
                                assertFalse(vm.uiState.isRunning)
                            } else assertSame(engine, vm.activeEngine)
                        }
                        if (kind != "takeover") {
                            // The isolated fake event has no worker waiting for the decision.
                            activity.cancelAgentLoop()
                            waitState(inst, "Fixture engine did not retire") { vm.activeEngine == null && !vm.uiState.isRunning }
                        }
                        assertNull(SilentExecAccessibilityService.get())
                    }
                } finally {
                    activity.cancelAgentLoop()
                    inst.runOnMainSync { activity.finish() }
                }
            }
        }
    }

    private fun withFixtureLocaleAndEvidenceTheme(
        inst: Instrumentation, lang: String, theme: ThemeMode, capture: Boolean, block: () -> Unit
    ) {
        if (!capture) {
            withFixtureLocale(inst, lang, block)
            return
        }
        val prefs = inst.targetContext.getSharedPreferences(AppSettings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val savedTheme = prefs.getString(AppSettings.KEY_THEME_MODE, null)
        try {
            assertTrue(prefs.edit().putString(AppSettings.KEY_THEME_MODE, theme.name).commit())
            withFixtureLocale(inst, lang, block)
        } finally {
            val restore = prefs.edit()
            if (savedTheme == null) restore.remove(AppSettings.KEY_THEME_MODE)
            else restore.putString(AppSettings.KEY_THEME_MODE, savedTheme)
            assertTrue(restore.commit())
        }
    }

    private fun capturePendingApproval(inst: Instrumentation, lang: String, theme: String) {
        val stem = "foreground-agent-approval-$lang-$theme"
        val screenshot = checkNotNull(inst.uiAutomation.takeScreenshot()) { "No foreground approval screenshot" }
        try {
            check(screenshot.width == 480 && screenshot.height == 800) { "Unexpected emulator screenshot dimensions" }
            val file = File(inst.targetContext.filesDir, "$stem.png")
            file.outputStream().use { output ->
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Foreground approval screenshot write failed" }
            }
            check(file.length() > 0)
            inst.sendStatus(2, Bundle().apply { putString("foreground_approval_gallery", stem) })
        } finally {
            screenshot.recycle()
        }
    }

    private fun shell(inst: Instrumentation, command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun waitState(inst: Instrumentation, message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ok = false
            inst.runOnMainSync { ok = predicate() }
            if (ok) return
            SystemClock.sleep(100)
        }
        error(message)
    }

    private fun awaitLabel(inst: Instrumentation, pkg: String, label: String, contains: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            inst.uiAutomation.rootInActiveWindow?.let { root ->
                if (root.packageName?.toString() == pkg) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        if (node.packageName?.toString() == pkg && node.isVisibleToUser &&
                            listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).any {
                                if (contains) it.contains(label) else it == label
                            }) return node
                        for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
                    }
                }
            }
            SystemClock.sleep(100)
        }
        error("Foreground approval label unavailable: $label")
    }

    private fun action(inst: Instrumentation, pkg: String, label: String): AccessibilityNodeInfo {
        val node = awaitLabel(inst, pkg, label)
        val target = generateSequence(node) { it.parent }.firstOrNull {
            it.packageName?.toString() == pkg && it.isVisibleToUser && it.isClickable && it.isEnabled
        } ?: error("No actionable foreground decision: $label")
        val bounds = Rect().also(target::getBoundsInScreen)
        val minPx = 48 * inst.targetContext.resources.displayMetrics.density
        assertTrue("Decision target is smaller than 48dp: $label $bounds",
            bounds.width() >= minPx - 1 && bounds.height() >= minPx - 1)
        return target
    }

    private fun tap(inst: Instrumentation, node: AccessibilityNodeInfo) {
        val rect = Rect().also(node::getBoundsInScreen)
        check(!rect.isEmpty)
        val down = SystemClock.uptimeMillis()
        for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, rect.exactCenterX(), rect.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(inst.uiAutomation.injectInputEvent(event, true))
            } finally { event.recycle() }
        }
    }
}
