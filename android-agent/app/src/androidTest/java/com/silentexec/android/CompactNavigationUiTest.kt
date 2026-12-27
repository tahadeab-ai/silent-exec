package com.silentexec.android

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/** Exercise the real app shell, not a disconnected layout mock. */
class CompactNavigationUiTest {
    private data class Tab(val label: String, val destination: AgentTab, val anchor: String)
    private data class Target(val label: String, val bounds: Rect)

    @Test
    fun compactNavigationKeepsBilingualTargetsAndRealDestinations() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val savedLanguage = prefs.getString(AppSettings.KEY_LANGUAGE, null)
        val savedLocales = AppCompatDelegate.getApplicationLocales()
        val savedOnboarding = settings.onboardingReadinessShown
        try {
            for (language in listOf("en", "ar")) {
                val ar = language == "ar"
                val tabs = if (ar) listOf(
                    Tab("محادثة", AgentTab.CHAT, "محادثة SilentExec"),
                    Tab("النماذج", AgentTab.MODELS, "النماذج المحلية (بدون إنترنت)"),
                    Tab("الإعدادات", AgentTab.SETTINGS, "بسيط")
                ) else listOf(
                    Tab("Chat", AgentTab.CHAT, "SilentExec Chat"),
                    Tab("Models", AgentTab.MODELS, "On-Device Edge Models"),
                    Tab("Settings", AgentTab.SETTINGS, "Simple")
                )
                // Set both the persisted and Android app locale before the Activity
                // applies it; a UI flag alone does not exercise Android RTL resources.
                assertTrue(prefs.edit().putString(AppSettings.KEY_LANGUAGE, language).commit())
                settings.onboardingReadinessShown = true
                inst.runOnMainSync {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language))
                }
                val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
                    fun ownState(destination: AgentTab): Boolean {
                        var ready = false
                        inst.runOnMainSync {
                            ready = !activity.isDestroyed && !activity.isFinishing &&
                                activity.hasWindowFocus() && MainActivity.activeInstance === activity &&
                                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity) &&
                                vm.hasRuntimeAdmission() && vm.chatState.historyLoaded &&
                                !vm.uiState.showPermissionsHub && vm.uiState.activeTab == destination &&
                                vm.uiState.isArabic == ar &&
                                activity.resources.configuration.locales[0].language == language &&
                                activity.resources.configuration.layoutDirection ==
                                    (if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR)
                        }
                        return ready
                    }

                    fun awaitDestination(tab: Tab) {
                        val until = SystemClock.uptimeMillis() + 15_000
                        while (SystemClock.uptimeMillis() < until) {
                            if (ownState(tab.destination) && hasVisibleAnchor(inst, context.packageName, tab.anchor)) return
                            SystemClock.sleep(100)
                        }
                        throw AssertionError("Destination not visible and owned: ${tab.destination}, locale=$language")
                    }

                    val minPx = (48 * activity.resources.displayMetrics.density).roundToInt()
                    fun verifyRow(row: List<Target>) {
                        row.forEach { (label, bounds) ->
                            assertTrue("Navigation target $label narrower than 48dp: $bounds", bounds.width() >= minPx - 1)
                            assertTrue("Navigation target $label shorter than 48dp: $bounds", bounds.height() >= minPx - 1)
                            if (activity.resources.configuration.fontScale <= 1.3f) {
                                val compactMaxPx = (70 * activity.resources.displayMetrics.density).roundToInt()
                                assertTrue("Normal-font navigation became oversized: $bounds", bounds.height() <= compactMaxPx + 1)
                            }
                        }
                        row.indices.forEach { i ->
                            for (j in i + 1 until row.size) {
                                assertTrue("Navigation targets overlap: ${row[i]} and ${row[j]}",
                                    !Rect.intersects(row[i].bounds, row[j].bounds))
                            }
                        }
                        val byX = row.sortedBy { it.bounds.centerX() }.map { it.label }
                        val expectedOrder = tabs.map { it.label }.let { if (ar) it.reversed() else it }
                        assertTrue("Unexpected physical navigation order for $language: $byX", byX == expectedOrder)
                    }

                    fun stableRow(from: Tab): List<Target> {
                        // The destination callback alone does not mean Compose has
                        // finished publishing its accessibility tree. Re-read the
                        // complete row twice from the currently owned screen.
                        val until = SystemClock.uptimeMillis() + 15_000
                        var previous: List<Target>? = null
                        while (SystemClock.uptimeMillis() < until) {
                            val row = if (ownState(from.destination)) bottomRow(inst, context.packageName, tabs.map { it.label }) else null
                            if (row != null && row == previous && hasVisibleAnchor(inst, context.packageName, from.anchor)) {
                                verifyRow(row)
                                return row
                            }
                            previous = row
                            SystemClock.sleep(120)
                        }
                        throw AssertionError("Stable visible navigation row unavailable: locale=$language from=${from.destination}")
                    }

                    var current = tabs[0]
                    awaitDestination(current)
                    verifyRow(stableRow(current))
                    for (destination in listOf(tabs[1], tabs[2], tabs[0])) {
                        val row = stableRow(current)
                        val target = row.single { it.label == destination.label }.bounds
                        // Use the measured, stable physical hit target. The previous
                        // fixture retained a snapshot node across composition and
                        // ACTION_CLICK returned false; never mistake that stale
                        // semantic handle for a failure of the visible tap target.
                        assertTrue("Navigation lost foreground before tap", ownState(current.destination))
                        tap(inst, target)
                        awaitDestination(destination)
                        verifyRow(stableRow(destination))
                        inst.sendStatus(2, Bundle().apply {
                            putString("compact_nav", "$language:${current.destination}->${destination.destination}")
                        })
                        current = destination
                    }
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            val restore = prefs.edit()
            if (savedLanguage == null) restore.remove(AppSettings.KEY_LANGUAGE)
            else restore.putString(AppSettings.KEY_LANGUAGE, savedLanguage)
            assertTrue(restore.commit())
            settings.onboardingReadinessShown = savedOnboarding
            inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(savedLocales) }
        }
    }

    private fun nodes(inst: Instrumentation, packageName: String): Pair<Rect, List<AccessibilityNodeInfo>>? {
        val root = inst.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != packageName) return null
        val window = Rect().also { root.getBoundsInScreen(it) }
        if (window.isEmpty) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val result = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && result.size < 1024) {
            val node = queue.removeFirst()
            result.add(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return window to result
    }

    private fun hasVisibleAnchor(inst: Instrumentation, packageName: String, anchor: String): Boolean =
        nodes(inst, packageName)?.second?.any { node ->
            node.packageName?.toString() == packageName && node.isVisibleToUser &&
                listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).any { it.contains(anchor) }
        } == true

    private fun bottomRow(inst: Instrumentation, packageName: String, labels: List<String>): List<Target>? {
        val (window, snapshot) = nodes(inst, packageName) ?: return null
        val targets = labels.map { label ->
            val candidates = snapshot.filter { node ->
                node.packageName?.toString() == packageName && node.isVisibleToUser &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)
            }.mapNotNull { node ->
                generateSequence(node) { it.parent }.firstOrNull {
                    it.packageName?.toString() == packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
                }?.let { Rect().also { bounds -> it.getBoundsInScreen(bounds) } }
            }.filter { !it.isEmpty && window.contains(it) && it.width() <= window.width() / 2 }
                .distinct()
            // Chat also appears in the composer; require the uniquely lowest
            // labelled clickable target in the same snapshot as Models and Settings.
            val bottom = candidates.maxOfOrNull { it.bottom } ?: return null
            val lowest = candidates.filter { it.bottom == bottom }.singleOrNull() ?: return null
            Target(label, lowest)
        }
        // Three equal-width weighted tabs form one bottom row, not a mixture of
        // unrelated controls, and remain centered even if the text wraps.
        val first = targets.first().bounds
        if (targets.any {
                abs(it.bounds.centerY() - first.centerY()) > 3 ||
                    abs(it.bounds.width() - first.width()) > 2
            }) return null
        return targets
    }

    private fun tap(inst: Instrumentation, bounds: Rect) {
        val down = SystemClock.uptimeMillis()
        fun event(action: Int) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                e.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue("Touch injection failed for $bounds", inst.uiAutomation.injectInputEvent(e, true))
            } finally {
                e.recycle()
            }
        }
        event(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(70)
        event(MotionEvent.ACTION_UP)
    }
}
