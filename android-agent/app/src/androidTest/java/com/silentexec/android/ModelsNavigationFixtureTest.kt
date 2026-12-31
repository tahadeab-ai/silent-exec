package com.silentexec.android

import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.graphics.Bitmap
import android.os.Bundle
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ModelsSection
import com.silentexec.android.ui.ProviderFeedbackKind
import com.silentexec.android.ui.components.CompactNavigationBar
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.screens.ModelsProvidersScreen
import com.silentexec.android.ui.theme.SilentExecTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real Compose UI, synthetic model callbacks, no network or model files. */
class ModelsNavigationFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun separatedDestinationsPreserveDraftAndTransferControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val activity = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val args = InstrumentationRegistry.getArguments()
        val dark = args.getString("modelsTheme") == "dark"
        val shape = args.getString("modelsShape") ?: "default"
        val capture = args.getString("captureModelsEvidence") == "true"
        assertTrue(shape in setOf("default", "tall", "compact", "large"))
        val scale = args.getString("expectFontScale")?.toFloatOrNull()
        scale?.let { assertEquals(it, activity.resources.configuration.fontScale, 0.02f) }
        val state = AgentUiState().apply { activeTab = AgentTab.MODELS }
        fun evidence(ar: Boolean, stage: String) {
            if (!capture) return
            check(inst.targetContext.packageName == "com.silentexec.android.debug")
            check(stage in setOf("installed", "discover", "providers"))
            checkNotNull(inst.targetContext.getSystemService(ConnectivityManager::class.java)).let {
                check(it.activeNetwork == null)
            }
            compose.waitForIdle()
            inst.waitForIdleSync()
            inst.runOnMainSync {
                check(MainActivity.activeInstance === activity && !activity.isDestroyed)
                check(state.activeTab == AgentTab.MODELS && state.apiKey.isBlank())
            }
            val root = checkNotNull(inst.uiAutomation.rootInActiveWindow)
            check(root.packageName?.toString() == inst.targetContext.packageName)
            val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
            try {
                val name = "rc39-models-${if (ar) "ar" else "en"}-${if (dark) "dark" else "light"}-$shape-$stage.png"
                File(inst.targetContext.filesDir, name).outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { bitmap.recycle() }
        }
        val installed = ModelCardState(ModelReleaseItem("fixture", "installed-fixture.gguf", 4096, "https://example.invalid/installed", null), true, false)
        val available = ModelCardState(ModelReleaseItem("fixture", "available-fixture.gguf", 4096, "https://example.invalid/available", null), false, false)
        var activations = 0
        var downloads = 0
        var providerCalls = 0
        var pauses = 0
        var resumes = 0
        var cancels = 0
        var removals = 0
        var pickerLaunches = 0
        val selectedImports = mutableListOf<Uri>()
        var pickerResult: Uri? = null
        val syntheticImport = Uri.parse("content://fixture.invalid/model.gguf")
        // Exercise the real ActivityResultContracts.OpenDocument registration and
        // callback without opening another app or granting access to any real file.
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?
            ) {
                val intent = contract.createIntent(activity, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                assertTrue(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.contains("*/*") == true)
                pickerLaunches++
                val uri = pickerResult
                if (uri == null) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        fun updateTransfer(model: ModelCardState, status: DownloadStatus?) {
            val index = state.models.indexOf(model)
            check(index >= 0)
            assertEquals(available.release.filename, model.release.filename)
            state.models[index] = model.copy(status = status)
        }
        fun section(name: String) {
            if (compose.onAllNodesWithTag("models_section_picker").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithTag("models_section_picker").assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput { click() }
            }
            compose.onNodeWithTag("models_section_$name").assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput { click() }
            assertEquals(ModelsSection.valueOf(name.uppercase(java.util.Locale.ROOT)), state.modelsSection)
            if (name != "providers") {
                for (tag in listOf("provider_submit_footer", "provider_test", "provider_activate", "provider_status_details")) {
                    assertTrue(compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
                }
            }
        }
        fun footerPinOnce(): androidx.compose.ui.unit.DpRect {
            val footer = compose.onNodeWithTag("provider_submit_footer").assertIsDisplayed()
            val area = footer.getBoundsInRoot()
            assertEquals(footer.getUnclippedBoundsInRoot(), area)
            val form = compose.onNodeWithTag("models_screen_list").getBoundsInRoot()
            assertTrue("Scrolling form must retain nonzero width and height",
                form.right - form.left > 0.dp && form.bottom - form.top > 0.dp)
            assertTrue("Footer must not overlap scrolling form", form.bottom <= area.top)
            val buttons = listOf("provider_activate", "provider_test").map { tag ->
                val control = compose.onNodeWithTag(tag).assertIsDisplayed()
                val bounds = control.getBoundsInRoot()
                assertEquals(control.getUnclippedBoundsInRoot(), bounds)
                assertTrue("Full provider target must remain at least 48dp",
                    bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
                assertTrue("Provider action lies outside footer", bounds.left >= area.left && bounds.top >= area.top &&
                    bounds.right <= area.right && bounds.bottom <= area.bottom)
                bounds
            }
            assertTrue("Provider controls overlap", buttons[0].right <= buttons[1].left || buttons[1].right <= buttons[0].left)
            return area
        }
        fun footerPin(): androidx.compose.ui.unit.DpRect {
            // Section changes and real keyboard focus release can reflow the
            // root between separate Compose geometry queries. Keep every
            // original full-layout assertion, but require a stable *fresh*
            // positive observation rather than a one-frame transition sample.
            // No extra user action, focus changes, or retry of a callback.
            val deadline = android.os.SystemClock.uptimeMillis() + 8_000L
            var prior: androidx.compose.ui.unit.DpRect? = null
            var since = 0L
            var samples = 0
            var rejected = 0
            var lastFailure: AssertionError? = null
            while (android.os.SystemClock.uptimeMillis() < deadline) {
                compose.waitForIdle()
                val sample = try {
                    footerPinOnce()
                } catch (failure: AssertionError) {
                    lastFailure = failure
                    rejected++
                    null
                }
                val now = android.os.SystemClock.uptimeMillis()
                if (sample == null || sample != prior) {
                    prior = sample
                    since = now
                    samples = if (sample == null) 0 else 1
                } else {
                    samples++
                }
                if (sample != null && samples >= 3 && now - since >= 300 &&
                    android.os.SystemClock.uptimeMillis() < deadline) {
                    inst.sendStatus(2, Bundle().apply {
                        putString("models_footer_stable_observation", "samples=$samples,rejected=$rejected")
                    })
                    return sample
                }
                android.os.SystemClock.sleep(100)
            }
            throw AssertionError("Provider footer never established stable full geometry within the deadline", lastFailure)
        }
        fun assertStatusDetails(ar: Boolean, label: String, message: String) {
            val button = compose.onNodeWithTag("provider_status_details")
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            compose.onNodeWithText(label).assertIsDisplayed()
            val description = if (ar) "حالة المزود: $label. عرض التفاصيل"
                else "Provider status: $label. Show details"
            compose.onNodeWithContentDescription(description).assertIsDisplayed()
            assertTrue(compose.onAllNodesWithTag("provider_test_status").fetchSemanticsNodes().isEmpty())
            val revisions = state.providerDraftRevision to state.providerDiscoveryRevision
            val calls = providerCalls
            button.performTouchInput { click() }
            compose.onNodeWithTag("provider_test_status").assertIsDisplayed()
            compose.onNodeWithText(message).assertIsDisplayed()
            val close = compose.onNodeWithTag("provider_status_close")
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val closeBounds = close.getBoundsInRoot()
            assertEquals(close.getUnclippedBoundsInRoot(), closeBounds)
            assertTrue(closeBounds.right - closeBounds.left >= 48.dp && closeBounds.bottom - closeBounds.top >= 48.dp)
            close.performTouchInput { click() }
            compose.waitForIdle()
            assertTrue(compose.onAllNodesWithTag("provider_test_status").fetchSemanticsNodes().isEmpty())
            assertEquals(revisions, state.providerDraftRevision to state.providerDiscoveryRevision)
            assertEquals(calls, providerCalls)
        }
        // Pure synthetic feedback setup; real pending/404/SSE HTTP evidence
        // is in ProviderActivationUiTest, not this navigation matrix.
        fun syntheticStatusCycle(ar: Boolean) {
            val pending = if (ar) "حد إخراج اختباري: 4096 رمز." else "Synthetic output limit: 4096 tokens."
            val failed = if (ar) "فشل اصطناعي. حد الإخراج: 4096 رمز." else "Synthetic failure. Output limit: 4096 tokens."
            val passed = if (ar) "نجاح اصطناعي. حد الإخراج: 4096 رمز." else "Synthetic success. Output limit: 4096 tokens."
            lateinit var ticket: AgentUiState.ProviderTestTicket
            inst.runOnMainSync {
                ticket = checkNotNull(state.beginProviderTest())
                state.setProviderFeedback(ProviderFeedbackKind.TESTING, pending)
            }
            compose.onNodeWithTag("provider_test").assertIsNotEnabled()
            compose.onNodeWithTag("provider_activate").assertIsNotEnabled()
            assertStatusDetails(ar, if (ar) "جارٍ الاختبار" else "Testing…", pending)
            inst.runOnMainSync {
                assertTrue(state.completeProviderTest(ticket, success = false))
                state.setProviderFeedback(ProviderFeedbackKind.TEST_FAILED, failed)
            }
            compose.onNodeWithTag("provider_activate").assertIsNotEnabled()
            assertStatusDetails(ar, if (ar) "فشل الاختبار" else "Test failed", failed)
            inst.runOnMainSync {
                val success = checkNotNull(state.beginProviderTest())
                assertTrue(state.completeProviderTest(success, success = true))
                state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, passed)
            }
            compose.onNodeWithTag("provider_activate").assertIsEnabled().assertHasClickAction()
            assertStatusDetails(ar, if (ar) "نجح الاختبار" else "Test passed", passed)
            assertEquals(0, providerCalls)
            inst.sendStatus(2, Bundle().apply {
                putString("models_feedback_fixture", "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:synthetic-pending-failed-passed-details")
            })
        }
        fun row(name: String) = compose.onNodeWithTag("models_screen_list").performScrollToKey(name)
        try {
            inst.runOnMainSync {
                state.models.addAll(listOf(installed, available))
                activity.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                        SilentExecTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, state.isArabic) {
                            val density = LocalDensity.current
                            val typing = WindowInsets.ime.getBottom(density) > 0
                            Scaffold(
                                modifier = Modifier.imePadding(),
                                bottomBar = {
                                    if (!typing) CompactNavigationBar(activeTab = AgentTab.MODELS, isArabic = state.isArabic, onSelect = {})
                                }
                            ) { innerPadding ->
                            ModelsProvidersScreen(
                                modifier = Modifier.padding(innerPadding),
                                state = state,
                                onSelectPreset = {},
                                onSaveCloudConfig = { providerCalls++ },
                                onTestConnection = { providerCalls++ },
                                onRefreshModels = {},
                                onDownloadModel = { model -> downloads++; updateTransfer(model, DownloadStatus.DOWNLOADING) },
                                onPauseModel = { model -> pauses++; updateTransfer(model, DownloadStatus.PAUSED) },
                                onResumeModel = { model -> resumes++; updateTransfer(model, DownloadStatus.DOWNLOADING) },
                                onCancelModel = { model -> cancels++; updateTransfer(model, null) },
                                onActivateModel = { model ->
                                    assertEquals(installed.release.filename, model.release.filename)
                                    activations++
                                },
                                onDeleteModel = { model ->
                                    assertEquals(installed.release.filename, model.release.filename)
                                    removals++
                                    assertTrue(state.models.remove(model))
                                },
                                onImportLocalModel = { selectedImports.add(it) }
                            )
                            }
                        }
                    }
                }
            }
            for (ar in listOf(false, true)) {
                inst.runOnMainSync {
                    state.isArabic = ar
                    state.models.clear()
                    state.models.addAll(listOf(installed, available))
                    state.apiModel = "fixture-${if (ar) "ar" else "en"}"
                }
                val startDownloads = downloads
                val startActivations = activations
                val startPauses = pauses
                val startResumes = resumes
                val startCancels = cancels
                val startRemovals = removals
                val startPickerLaunches = pickerLaunches
                val startImports = selectedImports.size
                section("installed")
                compose.onNodeWithTag("models_screen_list").performScrollToIndex(0)
                compose.onNodeWithText(if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models").assertIsDisplayed()
                evidence(ar, "installed")
                row(installed.release.filename)
                compose.onNodeWithTag("models_activate_${installed.release.filename}").performScrollTo().performClick()
                assertEquals(startActivations + 1, activations)
                assertTrue(compose.onAllNodesWithTag("provider_picker").fetchSemanticsNodes().isEmpty())

                // Cancel and then explicitly select a synthetic URI via the actual
                // import control; cancellation may not trigger the app callback.
                val importLabel = if (ar) "استيراد نموذج من الجهاز (.gguf / .litertlm)"
                    else "Local File Import (.gguf / .litertlm)"
                inst.runOnMainSync { pickerResult = null }
                compose.onNodeWithTag("models_screen_list").performScrollToIndex(0)
                compose.onNodeWithText(importLabel).performScrollTo().performClick()
                compose.waitForIdle()
                assertEquals(startPickerLaunches + 1, pickerLaunches)
                assertEquals(startImports, selectedImports.size)
                inst.runOnMainSync { pickerResult = syntheticImport }
                compose.onNodeWithText(importLabel).performScrollTo().performClick()
                compose.waitForIdle()
                assertEquals(startPickerLaunches + 2, pickerLaunches)
                assertEquals(startImports + 1, selectedImports.size)
                assertEquals(syntheticImport, selectedImports.last())

                val deleteLabel = if (ar) "حذف النموذج: ${installed.release.filename}" else "Delete model: ${installed.release.filename}"
                val deleteTitle = if (ar) "حذف النموذج من الجهاز؟" else "Remove model from this device?"
                row(installed.release.filename)
                compose.onNodeWithContentDescription(deleteLabel).performScrollTo().performClick()
                compose.onNodeWithText(deleteTitle).assertIsDisplayed()
                assertEquals(startRemovals, removals)
                compose.onNodeWithText(if (ar) "إلغاء" else "Cancel").performClick()
                assertEquals(startRemovals, removals)
                compose.onNodeWithContentDescription(deleteLabel).performScrollTo().performClick()
                compose.onNodeWithText(deleteTitle).assertIsDisplayed()
                compose.onNodeWithText(if (ar) "حذف النموذج" else "Remove model").performClick()
                compose.waitForIdle()
                assertEquals(startRemovals + 1, removals)
                assertTrue(state.models.none { it.release.filename == installed.release.filename })
                section("discover")
                compose.onNodeWithTag("models_screen_list").performScrollToKey("hf_discovery")
                compose.onNodeWithText(if (ar) "بحث مباشر في Hugging Face (GGUF)" else "Search Hugging Face (GGUF)").assertIsDisplayed()
                evidence(ar, "discover")
                row(available.release.filename)
                compose.onNodeWithTag("models_download_${available.release.filename}").performScrollTo().performClick()
                assertEquals(startDownloads + 1, downloads)
                section("installed")
                row(available.release.filename)
                compose.onNodeWithTag("models_item_${available.release.filename}").assertIsDisplayed()
                compose.onNodeWithText(if (ar) "إيقاف" else "Pause").performScrollTo().performClick()
                assertEquals(startPauses + 1, pauses)
                compose.onNodeWithText(if (ar) "استئناف" else "Resume").performScrollTo().performClick()
                assertEquals(startResumes + 1, resumes)
                compose.onNodeWithText(if (ar) "إلغاء" else "Cancel").performScrollTo().performClick()
                assertEquals(startCancels + 1, cancels)
                section("discover")
                row(available.release.filename)
                compose.onNodeWithTag("models_download_${available.release.filename}").performScrollTo().assertIsEnabled()
                section("providers")
                val fixedFooter = footerPin()
                compose.onNodeWithTag("models_screen_list").performScrollToKey("cloud_provider")
                compose.onNodeWithTag("provider_picker").performScrollTo().assertIsDisplayed()
                assertEquals("Form scroll moved the fixed footer", fixedFooter, footerPin())
                evidence(ar, "providers")
                syntheticStatusCycle(ar)
                compose.onNodeWithTag("provider_model_id").performScrollTo().performTextReplacement("fixture-edited")
                footerPin()
                compose.onNodeWithText(if (ar) "لم يُختبر" else "Not tested").assertIsDisplayed()
                assertNull(state.connectionTestMessage)
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsNotEnabled()
                val revision = state.providerDraftRevision
                val discoveryRevision = state.providerDiscoveryRevision
                section("discover")
                section("providers")
                footerPin()
                compose.onNodeWithTag("provider_model_id").performScrollTo()
                assertEquals("fixture-edited", state.apiModel)
                assertEquals(revision, state.providerDraftRevision)
                assertEquals(discoveryRevision, state.providerDiscoveryRevision)
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsNotEnabled()
                assertEquals(0, providerCalls)

                // Verify navigation preserves a previously verified UI draft.
                // Synthetic test ticket is NOT a durable credential receipt and
                // is not independent evidence of API success. Real HTTP acceptance
                // remains in ProviderActivationUiTest.
                inst.runOnMainSync {
                    val ticket = checkNotNull(state.beginProviderTest())
                    assertTrue(state.completeProviderTest(ticket, success = true))
                    state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, "synthetic verified UI state")
                }
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                section("installed")
                section("discover")
                section("providers")
                compose.onNodeWithTag("provider_model_id").performScrollTo()
                assertEquals("fixture-edited", state.apiModel)
                assertEquals(revision, state.providerDraftRevision)
                assertEquals(discoveryRevision, state.providerDiscoveryRevision)
                assertEquals("synthetic verified UI state", state.connectionTestMessage)
                assertEquals(ProviderFeedbackKind.TEST_PASSED, state.providerFeedbackKind)
                compose.onNodeWithText(if (ar) "نجح الاختبار" else "Test passed").assertIsDisplayed()
                compose.onNodeWithTag("provider_activate").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                assertEquals(0, providerCalls)
                inst.sendStatus(2, Bundle().apply {
                    putString("models_navigation_fixture", "${if (ar) "ar" else "en"}:${if (dark) "dark" else "light"}:$shape:synthetic-callbacks-verified")
                })
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }
}
