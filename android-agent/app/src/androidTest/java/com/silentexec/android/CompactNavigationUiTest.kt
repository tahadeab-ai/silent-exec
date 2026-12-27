package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** Exercise the real app shell, not a disconnected layout mock. */
class CompactNavigationUiTest {
    @Test
    fun compactNavigationKeepsBilingualTargetsAndRealDestinations() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        withFixtureLocale(inst, "en") {
            AppSettings(context).onboardingReadinessShown = true
            val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            try {
                awaitUiFixtureOwner(inst, activity)
                assertTrue("Expected English resource locale", activity.resources.configuration.locales[0].language == "en")
                lateinit var vm: SilentExecSessionViewModel
                inst.runOnMainSync {
                    vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                    vm.uiState.isArabic = false
                    vm.uiState.activeTab = AgentTab.CHAT
                }
                val minPx = (48 * activity.resources.displayMetrics.density).roundToInt()
                fun assertTarget(node: AccessibilityNodeInfo): Rect {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    assertTrue("Navigation target narrower than 48dp: $bounds", bounds.width() >= minPx - 1)
                    assertTrue("Navigation target shorter than 48dp: $bounds", bounds.height() >= minPx - 1)
                    if (activity.resources.configuration.fontScale <= 1.3f) {
                        val compactMaxPx = (70 * activity.resources.displayMetrics.density).roundToInt()
                        assertTrue("Normal-font navigation became oversized: $bounds", bounds.height() <= compactMaxPx + 1)
                    }
                    return bounds
                }
                fun navigate(label: String, destination: AgentTab) {
                    val node = awaitBottomTarget(inst, context.packageName, label)
                    assertTarget(node)
                    assertTrue("Could not activate tab: $label",
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    val until = SystemClock.uptimeMillis() + 8_000
                    var observed = false
                    while (!observed && SystemClock.uptimeMillis() < until) {
                        inst.runOnMainSync { observed = vm.uiState.activeTab == destination }
                        if (!observed) SystemClock.sleep(100)
                    }
                    assertTrue("Tab callback did not select $destination", observed)
                }
                fun verifyThree(labels: List<String>) {
                    val bounds = labels.map { assertTarget(awaitBottomTarget(inst, context.packageName, it)) }
                    bounds.indices.forEach { i ->
                        for (j in i + 1 until bounds.size) {
                            assertTrue("Navigation targets overlap: ${bounds[i]} and ${bounds[j]}",
                                !Rect.intersects(bounds[i], bounds[j]))
                        }
                    }
                }
                verifyThree(listOf("Chat", "Models", "Settings"))
                navigate("Models", AgentTab.MODELS)
                navigate("Settings", AgentTab.SETTINGS)
                navigate("Chat", AgentTab.CHAT)
                inst.runOnMainSync { vm.uiState.isArabic = true }
                verifyThree(listOf("محادثة", "النماذج", "الإعدادات"))
                navigate("النماذج", AgentTab.MODELS)
                navigate("الإعدادات", AgentTab.SETTINGS)
                navigate("محادثة", AgentTab.CHAT)
            } finally {
                inst.runOnMainSync { activity.finish() }
            }
        }
    }

    private fun awaitBottomTarget(
        inst: Instrumentation, packageName: String, label: String
    ): AccessibilityNodeInfo {
        val until = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < until) {
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                var bottommost: AccessibilityNodeInfo? = null
                var bottom = Int.MIN_VALUE
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    if (node.packageName?.toString() == packageName &&
                        node.isVisibleToUser &&
                        (node.text?.toString() == label || node.contentDescription?.toString() == label)
                    ) {
                        val target = generateSequence(node) { it.parent }.firstOrNull {
                            it.packageName?.toString() == packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
                        }
                        if (target != null) {
                            val r = Rect()
                            target.getBoundsInScreen(r)
                            // "Chat" can also appear in the composer. Pick the
                            // navigation target closest to the system bar.
                            if (!r.isEmpty && r.bottom > bottom) {
                                bottom = r.bottom
                                bottommost = target
                            }
                        }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
                }
                if (bottommost != null) return bottommost
            }
            SystemClock.sleep(120)
        }
        throw AssertionError("Visible navigation target unavailable: $label")
    }
}
