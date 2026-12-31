package com.silentexec.android

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Actual MainActivity Agent workspace preview, never model/action/reopen. */
class AgentControlReviewVisualFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private lateinit var activity: MainActivity
    private lateinit var vm: SilentExecSessionViewModel
    private lateinit var ui: UiAutomation

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun assertNoWork() {
        assertTrue(main { vm.hasRuntimeAdmission() && !vm.uiState.isRunning &&
            vm.activeEngine == null && !vm.agentModelWork.hasOutstandingWork() &&
            !vm.chatModelWork.hasOutstandingWork() && !vm.chatState.isStreaming &&
            !vm.chatState.isModelLoading })
        assertFalse(vm.llamaEngine.isLoaded())
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
    }

    private fun button(tag: String, label: String, enabled: Boolean = true): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag).assertIsDisplayed().assertContentDescriptionEquals(label)
        if (enabled) node.assertIsEnabled() else node.assertIsNotEnabled()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val density = main { activity.resources.displayMetrics.density }
        assertTrue("Minimum actual button width", bounds.width >= 48 * density - 0.5)
        assertTrue("Minimum actual button height", bounds.height >= 48 * density - 0.5)
        return node
    }

    private fun capture(name: String) {
        require(name.matches(Regex("agent-review-(?:ar|en)-(?:light|dark)-(?:100|200)-(?:top|identity|current|state)\\.png")))
        compose.waitForIdle()
        assertTrue(main { MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
            activity.lifecycle.currentState == Lifecycle.State.RESUMED })
        val image = requireNotNull(ui.takeScreenshot())
        try {
            assertEquals(360, image.width); assertEquals(640, image.height)
            val destination = File(ctx.filesDir, name)
            assertEquals(ctx.filesDir.canonicalFile, destination.canonicalFile.parentFile)
            assertTrue("Fresh owned fixture destination", destination.createNewFile())
            destination.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            assertTrue(destination.length() in 1024L..2_000_000L)
        } finally { image.recycle() }
    }

    @Test fun actualAgentReviewVisualMatrixCase() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("agentControlReviewVisualFixture") == "true")
        assumeTrue(BuildConfig.DEBUG && ctx.packageName == "com.silentexec.android.debug" &&
            android.os.Build.VERSION.SDK_INT == 31 && android.os.Build.SUPPORTED_ABIS.contains("x86_64"))
        val locale = requireNotNull(args.getString("reviewLocale")).also { require(it in setOf("ar", "en")) }
        val theme = requireNotNull(args.getString("reviewTheme")).also { require(it in setOf("light", "dark")) }
        val scale = requireNotNull(args.getString("reviewScale")).also { require(it in setOf("100", "200")) }
        val prefix = "agent-review-$locale-$theme-$scale"
        val ar = locale == "ar"
        fun tr(en: String, arabic: String) = if (ar) arabic else en
        assertTrue(Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).isNullOrEmpty())
        assertEquals("0", Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED))
        ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(ctx)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.executionMode = ExecutionMode.INTERACTIVE
        settings.onboardingReadinessShown = true
        settings.setLanguageAndApply(locale)
        settings.themeMode = if (theme == "dark") ThemeMode.DARK else ThemeMode.LIGHT
        try {
            activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            main {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
            }
            compose.waitUntil(20_000) { main {
                MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    vm.hasRuntimeAdmission() && vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked
            } }
            val config = main { activity.resources.configuration }
            assertEquals(360, config.screenWidthDp)
            assertEquals(160, config.densityDpi)
            assertEquals(locale, config.locales[0].language)
            assertTrue(abs(config.fontScale - (if (scale == "200") 2f else 1f)) < 0.02f)
            assertTrue(main { vm.uiState.isArabic == ar &&
                vm.uiState.themeMode == (if (theme == "dark") ThemeMode.DARK else ThemeMode.LIGHT) })
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            compose.waitUntil(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode } }
            assertNoWork()

            fun openPreview() {
                assertTrue(main { activity.openAgentControlReviewPreviewForTest() })
                compose.onNodeWithTag("agent_review_page").assertIsDisplayed()
                compose.onNodeWithTag("agent_review_preview_only").assertIsDisplayed()
                    .assertTextEquals(tr("Preview only", "معاينة فقط"))
                compose.onNodeWithTag("agent_review_title").assertIsDisplayed()
                    .assertTextEquals(tr("Review proposed action", "مراجعة الإجراء المقترح"))
                compose.onNodeWithTag("agent_review_no_action").assertIsDisplayed()
                    .assertTextEquals(tr("No action has run.", "لم يُنفّذ أي إجراء."))
                compose.onNodeWithTag("agent_review_unavailable").assertIsDisplayed()
                    .assertTextEquals(tr("Verified continuation unavailable.", "المتابعة الموثّقة غير متاحة."))
                button("agent_review_cancel", tr("Cancel review", "إلغاء المراجعة"))
                button("agent_review_reject", tr("Reject", "رفض"))
                button("agent_review_approve", tr("Approve and reopen", "الموافقة وإعادة الفتح"), enabled = false)
                compose.onNodeWithTag("silentexec_agent_workspace_scroll").assertDoesNotExist()
                assertNoWork()
            }
            openPreview()
            compose.onNodeWithTag("agent_review_goal").assertIsDisplayed()
            compose.onNodeWithText(tr("Enable focus mode in the sample application.", "فعّل وضع التركيز في التطبيق التجريبي.")).assertIsDisplayed()
            capture("$prefix-top.png")
            compose.onNodeWithTag("agent_review_scroll").performScrollToNode(hasTestTag("agent_review_package"))
            compose.onNodeWithTag("agent_review_package").assertIsDisplayed().assertTextEquals("example.silentexec.preview")
            compose.onNodeWithTag("agent_review_scroll").performScrollToNode(hasTestTag("agent_review_component"))
            compose.onNodeWithTag("agent_review_component").assertIsDisplayed()
                .assertTextEquals("example.silentexec.preview.SettingsActivity")
            capture("$prefix-identity.png")
            compose.onNodeWithTag("agent_review_scroll").performScrollToNode(hasTestTag("agent_review_current"))
            compose.onNodeWithTag("agent_review_current").assertIsDisplayed().assertTextEquals(tr("Off", "متوقف"))
            capture("$prefix-current.png")
            compose.onNodeWithTag("agent_review_scroll").performScrollToNode(hasTestTag("agent_review_proposed"))
            compose.onNodeWithTag("agent_review_proposed").assertIsDisplayed().assertTextEquals(tr("On", "مفعّل"))
            button("agent_review_approve", tr("Approve and reopen", "الموافقة وإعادة الفتح"), enabled = false)
            capture("$prefix-state.png")
            inst.sendStatus(2, Bundle().apply { putString("agent_review_fixture", "actual_review_screenshots") })

            // Actual physical touches. The disabled approve has no active
            // callback and no model/launch/control capability.
            button("agent_review_reject", tr("Reject", "رفض")).performTouchInput { click() }
            compose.onNodeWithText(tr("Review rejected", "رُفضت المراجعة")).assertIsDisplayed()
            compose.onNodeWithTag("agent_review_approve").assertDoesNotExist()
            assertNoWork()
            button("agent_review_back", tr("Back to Agent", "العودة إلى الوكيل")).performTouchInput { click() }
            compose.onNodeWithTag("agent_review_page").assertDoesNotExist()
            inst.sendStatus(2, Bundle().apply { putString("agent_review_fixture", "actual_reject_no_action") })

            openPreview()
            button("agent_review_cancel", tr("Cancel review", "إلغاء المراجعة")).performTouchInput { click() }
            compose.onNodeWithText(tr("Review cancelled", "أُلغيت المراجعة")).assertIsDisplayed()
            compose.onNodeWithTag("agent_review_approve").assertDoesNotExist()
            assertNoWork()
            button("agent_review_back", tr("Back to Agent", "العودة إلى الوكيل")).performTouchInput { click() }
            compose.onNodeWithTag("agent_review_page").assertDoesNotExist()
            inst.sendStatus(2, Bundle().apply { putString("agent_review_fixture", "actual_cancel_no_action") })

            openPreview()
            compose.onNodeWithTag("silentexec_nav_chat").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            compose.waitUntil(8_000) { main { vm.uiState.activeTab == AgentTab.CHAT } }
            compose.onNodeWithTag("agent_review_page").assertDoesNotExist()
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            compose.waitUntil(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT } }
            compose.onNodeWithTag("agent_review_page").assertDoesNotExist()
            compose.onNodeWithTag("silentexec_agent_workspace_scroll").assertIsDisplayed()
            assertNoWork()
            inst.sendStatus(2, Bundle().apply { putString("agent_review_fixture", "actual_navigation_invalidates_preview") })
        } finally {
            if (::activity.isInitialized) main { activity.finish() }
        }
    }
}
