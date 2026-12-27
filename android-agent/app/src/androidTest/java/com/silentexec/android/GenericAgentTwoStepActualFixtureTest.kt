package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.IdleWaiter
import com.silentexec.android.exec.SilentExecAccessibilityService
import org.junit.Test

/**
 * Actual Android observation/execution harness, not a model benchmark.
 * Only the decision JSON is scripted; all UI effects and checkpoints are real.
 */
class GenericAgentTwoStepActualFixtureTest {
    @Test fun freshGenericObservationDispatchesTwoRealVerifiedActions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("genericAgentTwoStep") == "true")
        val ctx = inst.targetContext
        val pkg = inst.context.packageName
        check(ctx.packageName == "com.silentexec.android.debug" && pkg == "com.silentexec.android.debug.test")
        val component = ComponentName(pkg, "com.silentexec.android.GenericAgentTwoStepSyntheticActivity")
        val serviceComponent = ComponentName(ctx.packageName, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags

        fun shell(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

        fun assertIsolated(serviceEnabled: Boolean) {
            check(cm.activeNetwork == null) { "Unexpected default network" }
            check(shell("settings get global airplane_mode_on") == "1")
            check(shell("settings get global mobile_data") == "0")
            check(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            check(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
            val enabledServices = shell("settings get secure enabled_accessibility_services")
            val enabled = shell("settings get secure accessibility_enabled")
            if (serviceEnabled) {
                check(enabled == "1" && ComponentName.unflattenFromString(enabledServices) == serviceComponent)
            } else {
                check(enabledServices == "null" || enabledServices.isEmpty())
                // Non-suppressing UiAutomation itself may set this global
                // flag without an enabled user accessibility service.
                check(enabled == "null" || enabled == "0" || enabled == "1")
            }
        }

        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier("generic_agent_fixture_$key", "id", pkg).also { check(it != 0) })

        fun activeRoot(expectedWindow: Int? = null): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != pkg || (expectedWindow != null && root.windowId != expectedWindow)) return null
            val window = ui.windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                ?: return null
            val windowRoot = window.root ?: return null
            if (window.id != root.windowId || windowRoot.windowId != window.id ||
                windowRoot.packageName?.toString() != pkg) return null
            return root
        }

        fun nodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val visible = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty()) {
                check(++visited <= 256) { "Synthetic tree exceeded bound" }
                val node = queue.removeFirst()
                check(node.packageName?.toString() == pkg && node.windowId == root.windowId && !node.isPassword) {
                    "Synthetic window identity changed"
                }
                if (node.isVisibleToUser) visible.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return visible
        }

        fun await(description: String, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                if (condition()) return
                SystemClock.sleep(80)
            }
            error(description)
        }

        // am instrument force-stops the target. Enable only from this
        // running process after the non-suppressing UiAutomation connection.
        // The outer disposable workflow independently restores these exact
        // original settings if instrumentation times out or fails.
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        check(originalServices == "null" || originalServices.isEmpty())
        check(originalEnabled == "null" || originalEnabled == "0" || originalEnabled == "1")
        var enableAttempted = false
        try {
            assertIsolated(serviceEnabled = false)
            check(Application.getProcessName() == ctx.packageName &&
                ctx.applicationInfo.processName == ctx.packageName)
            val serviceInfo = ctx.packageManager.getServiceInfo(serviceComponent, 0)
            check(serviceInfo.enabled && !serviceInfo.exported && serviceInfo.processName == ctx.packageName &&
                serviceInfo.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE")
            check(SilentExecAccessibilityService.get() == null)
            check(TaskStateStore.load(ctx) == null) { "Fixture requires a fresh checkpoint store" }
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            enableAttempted = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            await("Production service unavailable") { SilentExecAccessibilityService.get() != null }
            assertIsolated(serviceEnabled = true)
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val info = inst.context.packageManager.getActivityInfo(component, 0)
            check(info.enabled && info.exported && info.processName == pkg)
            val launch = shell("am start -W -n ${component.flattenToString()}")
            check(launch.lineSequence().any { it.trim() == "Status: ok" })
            await("Synthetic Activity not foreground") {
                activeRoot() != null && shell("dumpsys activity activities").lineSequence().any {
                    (it.contains("topResumedActivity") || it.contains("mResumedActivity")) &&
                        it.contains("$pkg/com.silentexec.android.GenericAgentTwoStepSyntheticActivity")
                }
            }
            val windowId = checkNotNull(activeRoot()).windowId
            check(windowId >= 0)
            val initialOrientation = ctx.resources.configuration.orientation

            fun stageIs(index: Int): Boolean {
                val root = activeRoot(windowId) ?: return false
                if (ctx.resources.configuration.orientation != initialOrientation) return false
                val visible = nodes(root)
                fun byId(key: String) = visible.filter { it.viewIdResourceName == fixtureId(key) }
                val states = byId("state")
                if (states.size != 1 || states.single().text?.toString() != when (index) {
                        0 -> "Stage A count=0/0"
                        1 -> "Stage B count=1/0"
                        2 -> "Stage C count=1/1"
                        else -> return false
                    }) return false
                val catalog = byId("catalog")
                val details = byId("details")
                val buttons = visible.filter { it.isClickable }
                val selected = when (index) {
                    0 -> if (catalog.size == 1 && details.isEmpty()) catalog.single() else return false
                    1 -> if (details.size == 1 && catalog.isEmpty()) details.single() else return false
                    2 -> return catalog.isEmpty() && details.isEmpty() && buttons.isEmpty()
                    else -> return false
                }
                return buttons.size == 1 && buttons.single() == selected &&
                    selected.isEnabled && selected.isClickable && !selected.isEditable &&
                    selected.className?.toString() == "android.widget.Button" &&
                    selected.text?.toString() == (if (index == 0) "Open catalog" else "Open details")
            }

            await("Stage A not visible") { stageIs(0) }
            check(IdleWaiter.awaitSettled(maxWaitMs = 1500L)) { "Fixture not quiet" }

            val goal = "Open catalog then open details in synthetic fixture"
            val executor = AndroidActionExecutor(ctx)
            val events = mutableListOf<AgentTraceEvent>()
            val requestedIds = mutableListOf<Int>()
            val checkpointIds = mutableSetOf<String>()
            var decisions = 0
            var dispatches = 0

            val agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    language = "en"
                    executionMode = ExecutionMode.INTERACTIVE
                    inferenceSource = InferenceSource.OFFLINE
                    fastRouterEnabled = false
                },
                // Do not supply a fake observation. Use the same production
                // observer as the generic Agent route.
                observer = AgentOrchestrator.defaultObserver(),
                context = ctx,
                maxSteps = 3,
                settleDelayMs = 1500L,
                screenControlAvailable = { SilentExecAccessibilityService.get() === service },
                customDecider = { prompt ->
                    val stage = decisions++
                    check(stage in 0..2 && stageIs(stage)) { "Script did not observe expected actual stage" }
                    // Inspect only the current serialized UI section; the goal
                    // or prior history cannot authorize a stale/absent ID.
                    val userRole = prompt.substringAfter("<|im_start|>user\n", missingDelimiterValue = "")
                        .substringBefore("<|im_end|>")
                    val records = userRole.substringAfterLast("\nUI: ", missingDelimiterValue = "")
                        .substringBefore("\n").trim()
                    check(records.isNotEmpty()) { "No complete current UI records" }
                    val marker = listOf("Stage A count=0/0", "Stage B count=1/0", "Stage C count=1/1")[stage]
                    check(Regex("(?:^| )\\d+:${Regex.escape(marker)}\\(txt\\)(?: |$)").containsMatchIn(records)) {
                        "Expected current-stage marker not offered"
                    }
                    if (stage == 2) {
                        check(prompt.contains("No offered clickable IDs.") && !records.contains("(btn)"))
                        """{"action":"done","target":"Synthetic fixture complete","platform":"android","confidence":1.0}"""
                    } else {
                        val label = if (stage == 0) "Open catalog" else "Open details"
                        val other = if (stage == 0) "Open details" else "Open catalog"
                        check(!records.contains(other))
                        val record = Regex("(?:^| )(\\d+):${Regex.escape(label)}\\(btn\\)(?: |$)")
                            .findAll(records).toList().singleOrNull()
                            ?: error("Expected unique current button record")
                        val id = record.groupValues[1].toInt()
                        val offered = Regex("Current clickable IDs: ([0-9, ]+)\\.")
                            .findAll(prompt).toList().singleOrNull()
                            ?.groupValues?.get(1)?.split(',')?.map { it.trim().toInt() }
                            ?: error("Missing unique current clickable-ID rule")
                        check(offered == listOf(id) && id in 1..40)
                        requestedIds.add(id)
                        """{"action":"ui_click","target":"#$id","platform":"android","confidence":1.0}"""
                    }
                },
                approvalAwarePerformer = { command, mode, approved ->
                    val stage = dispatches
                    check(stage in 0..1 && stageIs(stage)) { "Unexpected dispatch window or stage" }
                    check(SilentExecAccessibilityService.get() === service)
                    check(mode == ExecutionMode.INTERACTIVE && !approved)
                    check(command.action == ActionType.UI_CLICK &&
                        command.target == "#${requestedIds.getOrNull(stage)}") { "Unapproved fixture action" }
                    val saved = checkNotNull(TaskStateStore.load(ctx)) { "No durable pre-dispatch checkpoint" }
                    val checkpointId = checkNotNull(saved.checkpointId)
                    check(checkpointIds.add(checkpointId) && !saved.modelFree && saved.goal == goal)
                    check(saved.workingMemory.scratchpad["last_step"] ==
                        "Step ${stage + 1}: ui_click(${command.target})")
                    dispatches++
                    // The unchanged production executor must perform and
                    // verify the real Android click. No fabricated result.
                    val actual = executor.executeVerified(command, confirmed = false)
                    check(actual is ActionExecutionResult.Success && actual.verified) { "Real click was not verified" }
                    await("Real stage transition not independently observed") { stageIs(stage + 1) }
                    actual
                }
            )
            agent.run(goal) { event -> events.add(event) }
            check(decisions == 3 && dispatches == 2 && checkpointIds.size == 2 && requestedIds.size == 2)
            check(events.filterIsInstance<AgentTraceEvent.Observed>().map { it.step } == listOf(1, 2, 3))
            check(events.filterIsInstance<AgentTraceEvent.Observed>().all { it.packageName == pkg && it.elementCount > 0 })
            val acted = events.filterIsInstance<AgentTraceEvent.Acted>()
            check(acted.map { it.step } == listOf(1, 2) &&
                acted.all { it.command.action == ActionType.UI_CLICK && it.result.success })
            check(events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.ConfirmRequired || it == AgentTraceEvent.Cancelled })
            val terminal = events.last() as? AgentTraceEvent.Finished ?: error("No terminal script result")
            check(terminal.source == AgentCompletionSource.MODEL_REPORTED && terminal.stepsTaken == 3)
            check(stageIs(2)) { "Independent final screen proof missing" }
            SystemClock.sleep(250L)
            check(stageIs(2)) { "Duplicate or late synthetic click" }
            check(TaskStateStore.load(ctx) == null) { "Owned terminal checkpoint not retired" }
            check(SilentExecAccessibilityService.get() === service)
            assertIsolated(serviceEnabled = true)
            inst.sendStatus(2, Bundle().apply {
                putString("generic_agent_actual", "two_real_verified_clicks_fresh_observations_script_only")
                putString("generic_agent_checkpoint", "two_unique_pre_dispatch_records_retired")
                putString("generic_agent_postcondition", "catalog=1 details=1 no_extra_actions")
            })
        } finally {
            try {
                if (enableAttempted) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    if (originalEnabled == "null") shell("settings delete secure accessibility_enabled")
                    else shell("settings put secure accessibility_enabled $originalEnabled")
                    check(shell("settings get secure enabled_accessibility_services") == originalServices)
                    check(shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            }
        }
    }
}
