package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ActionType
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

/**
 * Real emulator package-manager query, exact Activity launch and strict
 * Accessibility action, with a real pinned local model choosing the target.
 *
 * This is an opt-in integration seam test, NOT yet the complete production
 * Agent UI route: the fixture supplies human selection and an in-memory
 * admission fence. A separate entry-UI test must exercise the real Start
 * callback, user-facing picker, persistent checkpoint and Stop before merge.
 */
class GenericBootstrapExternalFixtureTest {
    @Test fun arbitraryLocalGoalUsesVerifiedTargetAndRealModelAction() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue("Explicit disposable emulator fixture only", args.getString("genericAgentFixture") == "true")
        val context = inst.targetContext
        val testPackage = inst.context.packageName
        assertEquals("com.silentexec.android.debug", context.packageName)
        assertNotEquals(context.packageName, testPackage)
        assertTrue(testPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")))
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalMode = settings.executionMode
        val serviceComponent = ComponentName(context, SilentExecAccessibilityService::class.java)
        val a11y = checkNotNull(context.getSystemService(AccessibilityManager::class.java))
        val runtime = OnDeviceLlamaEngine(context)
        var activity: MainActivity? = null
        var serviceModified = false
        val cancelled = AtomicBoolean(false)
        val admitted = AtomicBoolean(false)
        val actionAdmitted = AtomicBoolean(false)
        val goal = "In Moonlight Desk, enable focus mode."
        val model = File(context.filesDir, "ci-qwen-chat-continuity.gguf").canonicalFile
        assertEquals(context.filesDir.canonicalFile, model.parentFile)
        val expectedHash = args.getString("genericAgentModelSha256").orEmpty()
        fun shell(command: String): String = auto.executeShellCommand(command).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        assertTrue("Only an isolated clean emulator may run this fixture", originalServices in listOf("", "null"))
        val originalEnabled = shell("settings get secure accessibility_enabled")
        assertTrue(originalEnabled in listOf("", "null", "0", "1"))
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("generic_agent_fixture", value) })
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun activePackage() = auto.rootInActiveWindow?.packageName?.toString()
        fun focusedHost(): Boolean {
            var result = false
            inst.runOnMainSync { result = activity?.hasWindowFocus() == true }
            return result
        }
        fun readToggle(label: String): Boolean? {
            val root = auto.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != testPackage) return null
            return root.findAccessibilityNodeInfosByText(label).filter {
                it.isVisibleToUser && it.isCheckable && it.packageName?.toString() == testPackage && it.text?.toString() == label
            }.singleOrNull()?.isChecked
        }

        try {
            // Pin actual staged bytes; no downloader or provider credentials in this test.
            assertEquals("aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", expectedHash)
            assertTrue("Pinned GGUF fixture missing", model.isFile)
            assertEquals(1_280_835_840L, model.length())
            val digest = MessageDigest.getInstance("SHA-256")
            model.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals(expectedHash, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            val host = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = host
            serviceModified = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(serviceComponent.flattenToString(), shell("settings get secure enabled_accessibility_services"))
            await("Disposable test service did not bind", 30_000) {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                    val info = it.resolveInfo?.serviceInfo ?: return@any false
                    ComponentName(info.packageName, info.name) == serviceComponent
                } && SilentExecAccessibilityService.get() != null
            }
            inst.runOnMainSync {
                val vm = ViewModelProvider(host)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            await("Actual host window is not ready") {
                activePackage() == context.packageName && focusedHost() &&
                    SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName == context.packageName
            }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            assertTrue("Strict external collector must reject own host",
                service.observeStrictGenericPlanning(goal) is StrictGenericPlanningResult.Unavailable)
            mark("host_self_tree_rejected")

            val request = GenericBootstrapRequest(goal, freshUserSend = true, offline = true, interactive = true,
                serviceConnected = true, checkpointEmpty = true, localPickerApproved = true)
            val lookup = LocalLauncherLookup.forApplication(context)
            val catalog = checkNotNull(lookup.genericCatalog(request)) { "Local launcher catalog failed" }
            val expected = LocalLauncherIdentity(testPackage, GenericBootstrapTargetActivity::class.java.name)
            val row = catalog.targets.single { it.identity == expected }
            assertEquals("Moonlight Desk", row.displayedLabel)
            val chosen = checkNotNull(catalog.select(row.id, request, focusedHost(), explicitUserChoice = true))
            val review = checkNotNull(AndroidExplicitAppLaunchDriver.captureGenericReviewStamp(context, chosen))
            val driver = AndroidExplicitAppLaunchDriver.forGenericApplication(context, chosen, review,
                hostOwnedAndFocused = ::focusedHost, cancelled = cancelled::get)
            var frame: StrictGenericDetailedResult.Ready<android.view.accessibility.AccessibilityNodeInfo>? = null
            val result = GenericAgentBootstrap(chosen, review, context.packageName).run(driver,
                claimAdmission = { reviewed, exactGoal ->
                    reviewed == review && exactGoal == goal && !cancelled.get() && admitted.compareAndSet(false, true)
                }, cancelled = cancelled::get, observeStrict = {
                    val detailed = service.observeStrictGenericDetailed(goal)
                    val ready = detailed as? StrictGenericDetailedResult.Ready<android.view.accessibility.AccessibilityNodeInfo>
                    if (ready != null) {
                        frame = ready
                        StrictGenericPlanningResult.Ready(ready.planningWindow)
                    } else (detailed as StrictGenericDetailedResult.Unavailable).result
                })
            assertTrue("Actual exact launch did not reach strict external planning", result is GenericAgentBootstrap.Result.ReadyForPlanning)
            val planning = result as GenericAgentBootstrap.Result.ReadyForPlanning
            assertEquals(goal, planning.goal)
            assertEquals(testPackage, activePackage())
            assertEquals(false, readToggle("Focus mode"))
            assertEquals(false, readToggle("Compact view"))
            mark("external_target_verified_before_model")
            val initial = checkNotNull(frame)
            val window = planning.frame.planningWindow
            val prompt = PromptFormatter.prepareCompactAgentPrompt(
                userGoal = planning.goal,
                foregroundPkg = window.packageName,
                screenRecords = window.elements.map { CompactAgentUiRecord.fromObservation(it.formatUltraCompact()) },
                indexedTargets = window.elements.map { it.index }.toSet(),
                clickableElementIds = window.elements.filter { it.isClickable }.map { it.index }.toSet(),
                editableElementIds = window.elements.filter { it.isEditable }.map { it.index }.toSet()
            )
            runtime.strictGbnfGrammar = true
            assertTrue("Actual native local model failed to load", runtime.loadModel(model, threads = 2, nCtx = 4096))
            val cmd = runtime.inferPreparedAgentActionCommandCancellable(prompt, "", 320, cancelled::get).getOrThrow()
            assertEquals("Model must choose a real observed click", ActionType.UI_CLICK, cmd.action)
            val text = cmd.target.orEmpty().trim()
            val numeric = Regex("#(\\d+)").matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()
            val target = numeric?.let { StrictGenericActionGate.Target.Id(it) }
                ?: StrictGenericActionGate.Target.Semantic(text)
            val ticket = checkNotNull(StrictGenericActionGate.bind(planning.frame, checkNotNull(prompt.targetAdmission),
                StrictGenericActionGate.Request(StrictGenericActionGate.Kind.CLICK, target))) {
                "Model target was not present/eligible in actual prompt"
            }
            // Test fixture authorization permits the requested Focus mode
            // toggle ONLY; a wrong model proposal must not touch the decoy.
            val offered = window.elements.single { it.index == ticket.offeredId }
            assertEquals("Focus mode", offered.label)
            assertTrue(offered.isCheckable)
            val direct = checkNotNull(StrictGenericAndroidDirectDriver.create(service, ticket, initial, goal))
            val attempt = StrictGenericDirectAttempt(ticket, direct)
            val effect = attempt.run(cancelled = cancelled::get, fence = StrictGenericDirectAttempt.AdmissionFence { commit ->
                if (!actionAdmitted.compareAndSet(false, true)) null else commit(
                    StrictGenericDirectAttempt.AdmissionState(SilentExecAccessibilityService.get() === service,
                        policyAndApprovalCurrent = true, checkpointCurrent = admitted.get(), cancelled = cancelled.get()))
            })
            assertTrue(effect is StrictGenericDirectAttempt.Result.Admitted)
            assertEquals(StrictGenericActionGate.Effect.VERIFIED_PROGRESS,
                (effect as StrictGenericDirectAttempt.Result.Admitted).effect)
            assertEquals(testPackage, activePackage())
            assertEquals(true, readToggle("Focus mode"))
            assertEquals(false, readToggle("Compact view"))
            mark("model_selected_and_real_external_toggle_verified")
        } finally {
            cancelled.set(true)
            runtime.unload()
            shell("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
            activity?.let { owner -> inst.runOnMainSync { owner.finish() } }
            settings.inferenceSource = originalSource
            settings.executionMode = originalMode
            if (serviceModified) {
                shell("settings delete secure enabled_accessibility_services")
                if (originalEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled")
                else shell("settings put secure accessibility_enabled $originalEnabled")
            }
        }
    }
}
