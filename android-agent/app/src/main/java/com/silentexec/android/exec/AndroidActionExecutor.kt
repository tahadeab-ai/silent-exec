package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.MemoryStore
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

sealed class ActionExecutionResult {
    data class Success(val detail: String, val verified: Boolean) : ActionExecutionResult()
    data class TargetNotFound(val target: String) : ActionExecutionResult()
    data class ExecutionFailed(val reason: String) : ActionExecutionResult()
    data class VerificationFailed(val reason: String) : ActionExecutionResult()
    data class Blocked(val reason: String) : ActionExecutionResult()
    data class NotImplemented(val reason: String) : ActionExecutionResult()
}

sealed class UiClickOutcome {
    data class TargetNotFound(val target: String) : UiClickOutcome()
    data class Failed(val reason: String) : UiClickOutcome()
    data class Dispatched(val detail: String, val stateToggled: Boolean = false) : UiClickOutcome()
}

sealed class UiTypeOutcome {
    data class TargetNotFound(val target: String) : UiTypeOutcome()
    data class Failed(val reason: String) : UiTypeOutcome()
    data class Typed(val actualText: String, val detail: String) : UiTypeOutcome()
}

interface UiActionDriver {
    fun activePackageName(): String
    fun computeScreenSignature(): String
    fun focusedNodeSummary(): String?
    fun performUiClickVerified(target: String): UiClickOutcome
    fun performNodeClick(target: String): UiClickOutcome? = null
    fun performGestureTap(target: String): UiClickOutcome? = null
    fun performShizukuTap(target: String): UiClickOutcome? = null
    fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome
    fun performUiScroll(direction: String): Boolean
    fun performUiBack(): Boolean
    fun performUiHome(): Boolean
    fun awaitSettled(maxWaitMs: Long = IdleWaiter.DEFAULT_MAX_WAIT_MS): Boolean
}

class AccessibilityServiceDriver(
    private val service: SilentExecAccessibilityService
) : UiActionDriver {
    override fun activePackageName(): String = service.activePackageName()
    override fun computeScreenSignature(): String = service.computeScreenSignature()
    override fun focusedNodeSummary(): String? = service.focusedNodeSummary()
    override fun performUiClickVerified(target: String): UiClickOutcome = service.performUiClickVerified(target)
    override fun performNodeClick(target: String): UiClickOutcome = service.performNodeClick(target)
    override fun performGestureTap(target: String): UiClickOutcome = service.performGestureTap(target)
    override fun performShizukuTap(target: String): UiClickOutcome = service.performShizukuTap(target)
    override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome =
        service.performUiTypeVerified(text, targetField, pressEnter)
    override fun performUiScroll(direction: String): Boolean = service.performUiScroll(direction)
    override fun performUiBack(): Boolean = service.performUiBack()
    override fun performUiHome(): Boolean = service.performUiHome()
    override fun awaitSettled(maxWaitMs: Long): Boolean = IdleWaiter.awaitSettled(maxWaitMs = maxWaitMs)
}

sealed class AndroidExecutionResult {
    data class Success(
        val action: String,
        val details: String,
        val targetResolved: String? = null
    ) : AndroidExecutionResult()

    data class ConfirmationRequired(
        val action: String,
        val prompt: String,
        val confidence: Double,
        val reason: String
    ) : AndroidExecutionResult()

    data class Blocked(
        val action: String,
        val reason: String
    ) : AndroidExecutionResult()

    data class Error(
        val action: String,
        val message: String
    ) : AndroidExecutionResult()

    data class NotImplemented(
        val action: String,
        val reason: String
    ) : AndroidExecutionResult()
}

internal fun foregroundMatchesResolvedPackage(activePackage: String, resolvedPackage: String): Boolean =
    resolvedPackage.isNotBlank() && activePackage == resolvedPackage

class AndroidActionExecutor(
    private val context: Context? = null,
    private val uiDriverProvider: () -> UiActionDriver? = {
        SilentExecAccessibilityService.get()?.let { AccessibilityServiceDriver(it) }
    }
) {

    fun getAppPackageName(): String? = context?.packageName

    fun moveTaskToBackIfActivity(): Boolean {
        val act = context as? android.app.Activity ?: return false
        act.runOnUiThread {
            runCatching { act.moveTaskToBack(true) }
        }
        return true
    }

    companion object {
        fun calculateVolumeIndex(pct: Int, maxVolume: Int = 15): Int {
            return Math.round((pct.coerceIn(0, 100) / 100.0) * maxVolume).toInt()
        }
    }

    fun executeVerified(cmd: ActionCommand, confirmed: Boolean = false): ActionExecutionResult {
        val actionName = cmd.action.wireName
        when (val decision = SafetyGate.evaluate(cmd)) {
            is SafetyDecision.Block -> return ActionExecutionResult.Blocked(decision.reason)
            is SafetyDecision.RequireConfirm -> {
                if (!confirmed) {
                    return ActionExecutionResult.Blocked("Confirmation required: ${decision.reason}")
                }
            }
            is SafetyDecision.AllowSilent -> Unit
        }

        return try {
            when (cmd.action) {
                ActionType.UI_CLICK -> handleUiClickVerified(cmd.target ?: "")
                ActionType.UI_TYPE -> handleUiTypeVerified(cmd)
                ActionType.UI_SCROLL -> handleUiScrollVerified(cmd.target ?: "down")
                ActionType.UI_BACK -> handleUiBackVerified()
                ActionType.OPEN_ANDROID_APP, ActionType.LAUNCH_APP ->
                    handleOpenAppVerified(cmd.target ?: "", cmd.args)
                ActionType.BATCH_ACTIONS -> handleBatchActionsVerified(cmd.effectiveBatchActions().orEmpty(), confirmed)
                else -> when (val res = execute(cmd, confirmed)) {
                    is AndroidExecutionResult.Success -> ActionExecutionResult.Success(res.details, verified = true)
                    is AndroidExecutionResult.Blocked -> ActionExecutionResult.Blocked(res.reason)
                    is AndroidExecutionResult.ConfirmationRequired -> ActionExecutionResult.Blocked(res.reason)
                    is AndroidExecutionResult.Error -> ActionExecutionResult.ExecutionFailed(res.message)
                    is AndroidExecutionResult.NotImplemented -> ActionExecutionResult.NotImplemented(res.reason)
                }
            }
        } catch (e: Exception) {
            ActionExecutionResult.ExecutionFailed(e.message ?: "Unknown execution error in $actionName")
        }
    }

    /**
     * Typed Fast Path only: open the official read-only Display settings panel.
     * No general settings fallback, coordinate, toggle, or package-only success.
     */
    internal fun executeVerifiedDisplaySettings(
        cmd: ActionCommand,
        confirmed: Boolean,
        isCancelled: () -> Boolean
    ): ActionExecutionResult {
        if (cmd.action != ActionType.OPEN_ANDROID_APP || cmd.target != DisplaySettingsEvidence.PACKAGE) {
            return ActionExecutionResult.Blocked("Invalid Display settings command")
        }
        when (val decision = SafetyGate.evaluate(cmd)) {
            is SafetyDecision.Block -> return ActionExecutionResult.Blocked(decision.reason)
            is SafetyDecision.RequireConfirm -> if (!confirmed) {
                return ActionExecutionResult.Blocked("Explicit confirmation required")
            }
            is SafetyDecision.AllowSilent -> Unit
        }
        fun cancelled() = isCancelled() || Thread.currentThread().isInterrupted
        if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
        val ctx = context ?: return ActionExecutionResult.VerificationFailed("Display settings requires Android")
        data class ResolvedPanel(val intent: Intent, val activityClasses: Set<String>)
        fun resolve(action: String): ResolvedPanel? {
            val pkg = DisplaySettingsEvidence.PACKAGE
            val intent = Intent(action).setPackage(pkg)
            val info = ctx.packageManager.resolveActivity(intent, PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo
                ?: return null
            if (info.packageName != pkg || (info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0) {
                return null
            }
            val classes = setOfNotNull(info.name, info.targetActivity)
                .map { if (it.startsWith(".")) pkg + it else it }.toSet()
            if (classes.isEmpty() || classes.any { !it.startsWith("$pkg.") }) return null
            return ResolvedPanel(intent.setComponent(ComponentName(pkg, info.name))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), classes)
        }
        val general: ResolvedPanel
        val display: ResolvedPanel
        try {
            general = resolve(Settings.ACTION_SETTINGS)
                ?: return ActionExecutionResult.VerificationFailed("System Settings unavailable")
            display = resolve(Settings.ACTION_DISPLAY_SETTINGS)
                ?: return ActionExecutionResult.VerificationFailed("Display settings unavailable")
        } catch (_: Exception) {
            return ActionExecutionResult.VerificationFailed("System Display settings could not be resolved")
        }
        if (general.activityClasses.intersect(display.activityClasses).isNotEmpty()) {
            return ActionExecutionResult.VerificationFailed("Display settings has no distinct verifiable activity")
        }
        val service = SilentExecAccessibilityService.get()
            ?: return ActionExecutionResult.VerificationFailed("Accessibility service not connected")
        if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
        val ticket = service.beginDisplaySettingsLaunch(display.activityClasses)
            ?: return ActionExecutionResult.VerificationFailed("Display settings event delivery unavailable or pending")
        val deadline = ticket.armedAt + DisplaySettingsEvidence.MAX_REQUEST_MS
        fun runTicket(): ActionExecutionResult {
            if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
            if (SilentExecAccessibilityService.get() !== service) {
                return ActionExecutionResult.VerificationFailed("Accessibility service changed before launch")
            }
            // The service's actual delivery policy must be confirmed before launch.
            // This wait is on the executor, never under the service lock or on main.
            val admissionDeadline = minOf(deadline, ticket.armedAt + 500L)
            while (!service.isDisplaySettingsDeliveryReady(ticket)) {
                if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
                if (SilentExecAccessibilityService.get() !== service || SystemClock.uptimeMillis() >= admissionDeadline) {
                    return ActionExecutionResult.VerificationFailed("Display settings event delivery unavailable")
                }
                Thread.sleep(25L)
            }
            // One explicit dispatch. Events at/before this timestamp are never proof.
            if (!service.markDisplaySettingsDispatch(ticket)) {
                return ActionExecutionResult.VerificationFailed("Display settings dispatch admission expired")
            }
            if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
            ctx.startActivity(display.intent)
            while (SystemClock.uptimeMillis() <= deadline) {
                if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
                if (SilentExecAccessibilityService.get() !== service) {
                    return ActionExecutionResult.VerificationFailed("Accessibility service changed during launch")
                }
                if (service.verifyDisplaySettingsLaunch(ticket)) {
                    if (cancelled()) return ActionExecutionResult.Blocked("Task cancelled")
                    if (SilentExecAccessibilityService.get() !== service) {
                        return ActionExecutionResult.VerificationFailed("Accessibility service changed during verification")
                    }
                    return ActionExecutionResult.Success("Display settings panel verified", verified = true)
                }
                Thread.sleep(75)
            }
            return ActionExecutionResult.VerificationFailed("Display settings panel not independently verified")
        }
        var restored = false
        val result = try {
            runTicket()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ActionExecutionResult.Blocked("Task cancelled")
        } catch (_: Exception) {
            ActionExecutionResult.ExecutionFailed("Display settings launch failed")
        } finally {
            restored = service.endDisplaySettingsLaunch(ticket)
        }
        // Give the already scheduled restoration a chance to confirm before
        // the same overall deadline, without delaying cancellation.
        while (!restored && !cancelled() && SystemClock.uptimeMillis() < deadline) {
            restored = service.isDisplaySettingsDeliveryRestored(ticket)
            if (restored) break
            try { Thread.sleep(25L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (!restored && !service.isDisplaySettingsDeliveryRestored(ticket)) {
            return ActionExecutionResult.VerificationFailed("Display settings delivery policy restoration not confirmed")
        }
        return result
    }

    fun execute(cmd: ActionCommand, confirmed: Boolean = false): AndroidExecutionResult {
        val actionName = cmd.action.wireName

        // ALWAYS evaluate SafetyGate first
        when (val decision = SafetyGate.evaluate(cmd)) {
            is SafetyDecision.Block -> {
                return AndroidExecutionResult.Blocked(
                    action = actionName,
                    reason = decision.reason
                )
            }
            is SafetyDecision.RequireConfirm -> {
                if (!confirmed) {
                    val prompt = "Confirm execution of action '$actionName' (target: '${cmd.target}'): ${decision.reason}"
                    return AndroidExecutionResult.ConfirmationRequired(
                        action = actionName,
                        prompt = prompt,
                        confidence = cmd.confidence,
                        reason = decision.reason
                    )
                }
            }
            is SafetyDecision.AllowSilent -> {
                // Allowed to proceed silently
            }
        }

        return try {
            NativeIntentExecutors.executeNative(context, cmd)?.let { return it }
            when (cmd.action) {
                ActionType.BATCH_ACTIONS -> {
                    handleBatchActions(cmd.effectiveBatchActions().orEmpty(), confirmed)
                }
                ActionType.OPEN_ANDROID_APP, ActionType.LAUNCH_APP -> {
                    handleOpenApp(cmd.target ?: "", cmd.args)
                }
                ActionType.OPEN_URL -> {
                    handleOpenUrl(cmd.target ?: "")
                }
                ActionType.SET_VOLUME -> {
                    handleSetVolume(cmd.target, cmd.args)
                }
                ActionType.COPY_TO_CLIPBOARD -> {
                    handleCopyToClipboard(cmd.target ?: "")
                }
                ActionType.TOGGLE_SETTING -> {
                    handleToggleSetting(cmd.target ?: "")
                }
                ActionType.SEND_MESSAGE -> {
                    handleSendMessage(cmd.target ?: "")
                }
                ActionType.OPEN_FILE, ActionType.OPEN_FOLDER, ActionType.SEARCH_FILES -> {
                    handleOpenFileOrFolder(cmd.target ?: "")
                }
                ActionType.CREATE_NOTE -> {
                    handleCreateNote(cmd.target ?: "")
                }
                ActionType.UI_BACK -> {
                    handleUiBack()
                }
                ActionType.UI_HOME -> {
                    handleUiHome()
                }
                ActionType.UI_SCROLL -> {
                    handleUiScroll(cmd.target ?: "down")
                }
                ActionType.UI_CLICK -> {
                    handleUiClick(cmd.target ?: "")
                }
                ActionType.UI_TYPE -> {
                    handleUiType(cmd)
                }
                ActionType.WAIT, ActionType.WEB_FETCH ->
                    AndroidExecutionResult.Blocked(actionName, "Action is disabled on Android")
                ActionType.REPLY -> {
                    val replyText = when {
                        cmd.args is JsonObject && (cmd.args as JsonObject)["text"] != null -> {
                            (cmd.args as JsonObject)["text"]?.jsonPrimitive?.content ?: ""
                        }
                        else -> cmd.target ?: ""
                    }
                    AndroidExecutionResult.Success(
                        action = "reply",
                        details = replyText,
                        targetResolved = replyText
                    )
                }
                ActionType.READ_FILE -> {
                    handleReadFile(cmd.target ?: "")
                }
                ActionType.WRITE_FILE -> {
                    val content = when {
                        cmd.args is JsonObject && (cmd.args as JsonObject)["content"] != null -> {
                            (cmd.args as JsonObject)["content"]?.jsonPrimitive?.content ?: ""
                        }
                        else -> ""
                    }
                    handleWriteFile(cmd.target ?: "", content)
                }
                ActionType.MEMORY_SAVE -> {
                    handleMemorySave(cmd.target, cmd.args)
                }
                ActionType.DONE -> {
                    AndroidExecutionResult.Success(
                        action = "done",
                        details = "ReAct loop completed; task done",
                        targetResolved = null
                    )
                }
                else -> {
                    AndroidExecutionResult.NotImplemented(
                        action = actionName,
                        reason = "Action '$actionName' is not implemented on Android"
                    )
                }
            }
        } catch (e: Exception) {
            AndroidExecutionResult.Error(
                action = actionName,
                message = e.message ?: "Unknown execution error"
            )
        }
    }

    private fun handleBatchActionsVerified(
        subActions: List<ActionCommand>,
        confirmed: Boolean
    ): ActionExecutionResult {
        if (subActions.isEmpty() || subActions.size > 4) {
            return ActionExecutionResult.ExecutionFailed("batch_actions requires 1..4 sub-actions")
        }
        var executed = 0
        for ((idx, sub) in subActions.withIndex()) {
            when (val res = executeVerified(sub, confirmed = confirmed)) {
                is ActionExecutionResult.Success -> {
                    executed++
                    if (idx < subActions.lastIndex) {
                        IdleWaiter.awaitSettled(maxWaitMs = 250L)
                    }
                }
                is ActionExecutionResult.Blocked -> return res
                is ActionExecutionResult.TargetNotFound ->
                    return ActionExecutionResult.TargetNotFound("Batch step ${idx + 1} (${sub.action.wireName}): ${res.target}")
                is ActionExecutionResult.VerificationFailed ->
                    return ActionExecutionResult.VerificationFailed("Batch step ${idx + 1} (${sub.action.wireName}): ${res.reason}")
                is ActionExecutionResult.ExecutionFailed ->
                    return ActionExecutionResult.ExecutionFailed("Batch step ${idx + 1} (${sub.action.wireName}) failed: ${res.reason}")
                is ActionExecutionResult.NotImplemented ->
                    return ActionExecutionResult.NotImplemented("Batch step ${idx + 1} (${sub.action.wireName}): ${res.reason}")
            }
        }
        return ActionExecutionResult.Success(
            detail = "Executed $executed batched UI actions",
            verified = true
        )
    }

    private fun handleBatchActions(subActions: List<ActionCommand>, confirmed: Boolean): AndroidExecutionResult {
        return when (val res = handleBatchActionsVerified(subActions, confirmed)) {
            is ActionExecutionResult.Success -> AndroidExecutionResult.Success("batch_actions", res.detail)
            is ActionExecutionResult.Blocked -> AndroidExecutionResult.Blocked("batch_actions", res.reason)
            is ActionExecutionResult.TargetNotFound -> AndroidExecutionResult.Error("batch_actions", "Target not found: ${res.target}")
            is ActionExecutionResult.VerificationFailed -> AndroidExecutionResult.Error("batch_actions", res.reason)
            is ActionExecutionResult.ExecutionFailed -> AndroidExecutionResult.Error("batch_actions", res.reason)
            is ActionExecutionResult.NotImplemented -> AndroidExecutionResult.NotImplemented("batch_actions", res.reason)
        }
    }

    private fun launchYouTubeSearch(query: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "launch_app",
            details = "Simulated YouTube search for '$query'",
            targetResolved = query
        )

        return try {
            val intent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra("query", query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            AndroidExecutionResult.Success(
                action = "launch_app",
                details = "Dispatched YouTube search",
                targetResolved = intent.`package`
            )
        } catch (_: Exception) {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(webIntent)
            AndroidExecutionResult.Success(
                action = "open_url",
                details = "Opened YouTube web search in a browser",
                targetResolved = null
            )
        }
    }

    private fun handleOpenApp(target: String, args: JsonElement? = null): AndroidExecutionResult {
        if (target.isBlank()) {
            return AndroidExecutionResult.Error("open_android_app", "Target application name is empty")
        }

        val targetNorm = target.trim().lowercase()

        // Support native YouTube search intent if query present in args or target
        val searchParam = if (args is JsonObject) {
            args["query"]?.jsonPrimitive?.content ?: args["search"]?.jsonPrimitive?.content
        } else null

        if (!searchParam.isNullOrBlank() && (targetNorm.contains("youtube") || targetNorm.contains("يوتيوب"))) {
            return launchYouTubeSearch(searchParam)
        }

        if (targetNorm.startsWith("youtube:") || targetNorm.startsWith("youtube search:")) {
            val q = target.substringAfter(":").trim()
            if (q.isNotBlank()) return launchYouTubeSearch(q)
        }

        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "open_android_app",
            details = "Simulated application launch: $target",
            targetResolved = target
        )

        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolveInfos = pm.queryIntentActivities(mainIntent, 0)

        // 1. Try exact package name
        var launchIntent = if (targetNorm == FastIntent.ANDROID_SETTINGS.packageName) {
            // Only the platform Settings activity, never a fuzzy label match.
            val intent = Intent(Settings.ACTION_SETTINGS).setPackage(targetNorm)
            val resolved = pm.resolveActivity(intent, PackageManager.MATCH_SYSTEM_ONLY)
            resolved?.activityInfo?.takeIf {
                it.packageName == targetNorm &&
                    (it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            }?.let { intent.setClassName(it.packageName, it.name) }
        } else pm.getLaunchIntentForPackage(target.trim())
        // 2. Fuzzy match application label
        if (launchIntent == null && !FastIntentRouter.requiresExactPackage(targetNorm)) {
            val match = resolveInfos.firstOrNull { ri ->
                val label = ri.loadLabel(pm).toString().lowercase()
                label == targetNorm || label.contains(targetNorm) || targetNorm.contains(label)
            }

            if (match != null) {
                val pkgName = match.activityInfo.packageName
                launchIntent = pm.getLaunchIntentForPackage(pkgName)
            }
        }

        return if (launchIntent != null) {
            val expectedPackage = launchIntent.component?.packageName ?: launchIntent.`package`
            if (expectedPackage.isNullOrBlank()) {
                return AndroidExecutionResult.Error("open_android_app", "Launch intent did not resolve to an explicit package")
            }
            if (FastIntentRouter.requiresExactPackage(targetNorm) && expectedPackage != targetNorm) {
                return AndroidExecutionResult.Error("open_android_app", "Application resolved to a different package")
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launchIntent)
            AndroidExecutionResult.Success(
                action = "open_android_app",
                details = "Launched application successfully",
                targetResolved = expectedPackage
            )
        } else {
            AndroidExecutionResult.Error(
                action = "open_android_app",
                message = "Application '$target' not found on device"
            )
        }
    }

    private fun handleOpenUrl(target: String): AndroidExecutionResult {
        val uriString = com.silentexec.android.nlp.PromptFormatter.normalizeOpenUrlTarget(target, null)
            ?: if (!target.startsWith("http://") && !target.startsWith("https://")) {
                "https://$target"
            } else {
                target
            }

        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "open_url",
            details = "Simulated browser URI: $uriString",
            targetResolved = uriString
        )

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)

        return AndroidExecutionResult.Success(
            action = "open_url",
            details = "Opened browser URI",
            targetResolved = uriString
        )
    }

    private fun handleSetVolume(target: String?, args: JsonElement? = null): AndroidExecutionResult {
        val pct: Int = when {
            target?.equals("mute", ignoreCase = true) == true || target == "0" -> 0
            args is JsonObject && args["level"] != null -> {
                args["level"]?.jsonPrimitive?.intOrNull ?: 0
            }
            else -> {
                target?.filter { it.isDigit() }?.toIntOrNull() ?: 50
            }
        }

        val ctx = context
        val maxVolume = if (ctx != null) {
            val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } else {
            15 // Standard Android default stream max volume for tests and simulation
        }

        val targetIndex = calculateVolumeIndex(pct, maxVolume)

        if (ctx != null) {
            val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, AudioManager.FLAG_SHOW_UI)
        }

        return AndroidExecutionResult.Success(
            action = "set_volume",
            details = "Volume set to $targetIndex/$maxVolume (pct=$pct%)",
            targetResolved = targetIndex.toString()
        )
    }

    private fun handleReadFile(filePath: String): AndroidExecutionResult {
        if (filePath.isBlank()) {
            return AndroidExecutionResult.Error("read_file", "File path is empty")
        }
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "read_file",
            details = "Simulated read file: $filePath",
            targetResolved = filePath
        )
        val file = File(filePath)
        if (!file.exists()) {
            return AndroidExecutionResult.Error("read_file", "File not found: $filePath")
        }
        return try {
            val text = file.readText().take(32768)
            AndroidExecutionResult.Success(
                action = "read_file",
                details = text,
                targetResolved = filePath
            )
        } catch (e: Exception) {
            AndroidExecutionResult.Error("read_file", "Failed to read file: ${e.message}")
        }
    }

    private fun handleWriteFile(filePath: String, content: String): AndroidExecutionResult {
        if (filePath.isBlank()) {
            return AndroidExecutionResult.Error("write_file", "File path is empty")
        }
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "write_file",
            details = "Simulated write file to: $filePath (${content.length} chars)",
            targetResolved = filePath
        )
        return try {
            val file = File(filePath)
            file.parentFile?.mkdirs()
            file.writeText(content)
            AndroidExecutionResult.Success(
                action = "write_file",
                details = "Wrote ${content.length} characters to $filePath",
                targetResolved = filePath
            )
        } catch (e: Exception) {
            AndroidExecutionResult.Error("write_file", "Failed to write file: ${e.message}")
        }
    }

    private fun handleMemorySave(target: String?, args: JsonElement?): AndroidExecutionResult {
        val key = when {
            args is JsonObject && args["key"] != null -> {
                args["key"]?.jsonPrimitive?.content ?: "preference"
            }
            target != null && target.contains(":") -> {
                target.substringBefore(":").trim()
            }
            else -> target ?: "preference"
        }
        val content = when {
            args is JsonObject && args["content"] != null -> {
                args["content"]?.jsonPrimitive?.content ?: ""
            }
            args is JsonObject && args["value"] != null -> {
                args["value"]?.jsonPrimitive?.content ?: ""
            }
            target != null && target.contains(":") -> {
                target.substringAfter(":").trim()
            }
            else -> target ?: ""
        }
        val saved = MemoryStore.saveMemory(key, content)
        return AndroidExecutionResult.Success(
            action = "memory_save",
            details = "Saved memory '${saved.key}': ${saved.content}",
            targetResolved = saved.key
        )
    }

    private fun handleCopyToClipboard(target: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "copy_to_clipboard",
            details = "Simulated clipboard copy: $target",
            targetResolved = target
        )

        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("SilentExec", target)
        clipboard.setPrimaryClip(clip)

        return AndroidExecutionResult.Success(
            action = "copy_to_clipboard",
            details = "Copied text to clipboard",
            targetResolved = target
        )
    }

    private fun handleToggleSetting(target: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "toggle_setting",
            details = "Simulated setting toggle: $target",
            targetResolved = target
        )

        val action = when (target.lowercase().trim()) {
            "wifi", "واي فاي", "الواي فاي" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "بلوتوث", "البلوتوث" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "شاشة", "السطوع" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "صوت", "الأصوات" -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }

        val intent = Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)

        return AndroidExecutionResult.Success(
            action = "toggle_setting",
            details = "Opened system settings panel for $target",
            targetResolved = target
        )
    }

    private fun handleSendMessage(target: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "send_message",
            details = "Simulated send message: $target",
            targetResolved = target
        )

        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:$target")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)

        return AndroidExecutionResult.Success(
            action = "send_message",
            details = "Dispatched SMS composer",
            targetResolved = target
        )
    }

    private fun handleOpenFileOrFolder(target: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.NotImplemented(
            action = "open_file",
            reason = "No Android context available to open '$target'"
        )

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://"), "*/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            AndroidExecutionResult.Success(
                action = "open_file",
                details = "Dispatched storage view intent",
                targetResolved = target
            )
        } catch (e: Exception) {
            AndroidExecutionResult.NotImplemented(
                action = "open_file",
                reason = "File/folder opening unsupported for '$target': ${e.message ?: "no handler"}"
            )
        }
    }

    private fun handleCreateNote(target: String): AndroidExecutionResult {
        val ctx = context ?: return AndroidExecutionResult.Success(
            action = "create_note",
            details = "Simulated note creation: $target",
            targetResolved = target
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(Intent.createChooser(intent, "Save Note").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })

        return AndroidExecutionResult.Success(
            action = "create_note",
            details = "Dispatched note creation",
            targetResolved = target
        )
    }

    private fun handleUiBack(): AndroidExecutionResult {
        return when (val res = handleUiBackVerified()) {
            is ActionExecutionResult.Success -> AndroidExecutionResult.Success("ui_back", res.detail, null)
            is ActionExecutionResult.ExecutionFailed -> AndroidExecutionResult.Error("ui_back", res.reason)
            is ActionExecutionResult.VerificationFailed -> AndroidExecutionResult.Error("ui_back", res.reason)
            is ActionExecutionResult.TargetNotFound -> AndroidExecutionResult.Error("ui_back", res.target)
            is ActionExecutionResult.Blocked -> AndroidExecutionResult.Blocked("ui_back", res.reason)
            is ActionExecutionResult.NotImplemented -> AndroidExecutionResult.NotImplemented("ui_back", res.reason)
        }
    }

    private fun handleUiHome(): AndroidExecutionResult {
        val svc = SilentExecAccessibilityService.get()
        val handled = svc?.performUiHome() ?: false
        if (!handled) {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context?.startActivity(homeIntent)
        }
        return AndroidExecutionResult.Success(
            action = "ui_home",
            details = "Navigated to home screen",
            targetResolved = null
        )
    }

    private fun handleUiScroll(direction: String): AndroidExecutionResult {
        return when (val res = handleUiScrollVerified(direction)) {
            is ActionExecutionResult.Success -> AndroidExecutionResult.Success("ui_scroll", res.detail, direction)
            is ActionExecutionResult.ExecutionFailed -> AndroidExecutionResult.Error("ui_scroll", res.reason)
            is ActionExecutionResult.VerificationFailed -> AndroidExecutionResult.Error("ui_scroll", res.reason)
            is ActionExecutionResult.TargetNotFound -> AndroidExecutionResult.Error("ui_scroll", res.target)
            is ActionExecutionResult.Blocked -> AndroidExecutionResult.Blocked("ui_scroll", res.reason)
            is ActionExecutionResult.NotImplemented -> AndroidExecutionResult.NotImplemented("ui_scroll", res.reason)
        }
    }

    private fun handleUiClick(target: String): AndroidExecutionResult {
        return when (val res = handleUiClickVerified(target)) {
            is ActionExecutionResult.Success -> AndroidExecutionResult.Success("ui_click", res.detail, target)
            is ActionExecutionResult.TargetNotFound -> AndroidExecutionResult.Error("ui_click", "TargetNotFound: ${res.target}")
            is ActionExecutionResult.ExecutionFailed -> AndroidExecutionResult.Error("ui_click", res.reason)
            is ActionExecutionResult.VerificationFailed -> AndroidExecutionResult.Error("ui_click", res.reason)
            is ActionExecutionResult.Blocked -> AndroidExecutionResult.Blocked("ui_click", res.reason)
            is ActionExecutionResult.NotImplemented -> AndroidExecutionResult.NotImplemented("ui_click", res.reason)
        }
    }

    private fun handleUiType(cmd: ActionCommand): AndroidExecutionResult {
        return when (val res = handleUiTypeVerified(cmd)) {
            is ActionExecutionResult.Success -> AndroidExecutionResult.Success("ui_type", res.detail, cmd.target)
            is ActionExecutionResult.TargetNotFound -> AndroidExecutionResult.Error("ui_type", "TargetNotFound: ${res.target}")
            is ActionExecutionResult.ExecutionFailed -> AndroidExecutionResult.Error("ui_type", res.reason)
            is ActionExecutionResult.VerificationFailed -> AndroidExecutionResult.Error("ui_type", res.reason)
            is ActionExecutionResult.Blocked -> AndroidExecutionResult.Blocked("ui_type", res.reason)
            is ActionExecutionResult.NotImplemented -> AndroidExecutionResult.NotImplemented("ui_type", res.reason)
        }
    }

    private fun handleOpenAppVerified(target: String, args: JsonElement? = null): ActionExecutionResult {
        val launchRes = handleOpenApp(target, args)
        if (launchRes !is AndroidExecutionResult.Success) {
            return when (launchRes) {
                is AndroidExecutionResult.Error -> ActionExecutionResult.ExecutionFailed(launchRes.message)
                is AndroidExecutionResult.Blocked -> ActionExecutionResult.Blocked(launchRes.reason)
                is AndroidExecutionResult.ConfirmationRequired -> ActionExecutionResult.Blocked(launchRes.reason)
                is AndroidExecutionResult.Success -> ActionExecutionResult.Success(launchRes.details, verified = true)
                is AndroidExecutionResult.NotImplemented -> ActionExecutionResult.NotImplemented(launchRes.reason)
            }
        }
        val driver = uiDriverProvider()
            ?: return if (context == null) {
                ActionExecutionResult.Success(launchRes.details, verified = true)
            } else {
                ActionExecutionResult.VerificationFailed("Cannot verify openApp('$target'): accessibility service not connected")
            }

        val resolvedPackage = launchRes.targetResolved
            ?: return ActionExecutionResult.VerificationFailed(
                "No explicit app package was resolved; foreground app could not be verified"
            )
        val deadline = System.currentTimeMillis() + 2000L
        while (System.currentTimeMillis() < deadline) {
            val activePkg = driver.activePackageName()
            if (foregroundMatchesResolvedPackage(activePkg, resolvedPackage)) {
                return ActionExecutionResult.Success(
                    detail = "Foreground package verified: $resolvedPackage",
                    verified = true
                )
            }
            driver.awaitSettled(maxWaitMs = 200L)
        }
        val actualPkg = driver.activePackageName().ifBlank { "unknown" }
        return ActionExecutionResult.VerificationFailed(
            "openApp('$target') did not bring target package to foreground within timeout (active=$actualPkg)"
        )
    }

    private fun handleUiBackVerified(): ActionExecutionResult {
        val driver = uiDriverProvider()
            ?: return ActionExecutionResult.ExecutionFailed("Accessibility service not connected for ui_back")
        val beforeHash = driver.computeScreenSignature()
        val beforePkg = driver.activePackageName()
        if (!driver.performUiBack()) {
            return ActionExecutionResult.ExecutionFailed("performGlobalAction(GLOBAL_ACTION_BACK) returned false")
        }
        driver.awaitSettled(maxWaitMs = 1500L)
        val changed = driver.computeScreenSignature() != beforeHash || driver.activePackageName() != beforePkg
        return if (changed) {
            ActionExecutionResult.Success("Navigated back and screen updated", verified = true)
        } else {
            ActionExecutionResult.VerificationFailed("ui_back dispatched but screen state did not change")
        }
    }

    private fun handleUiScrollVerified(direction: String): ActionExecutionResult {
        val driver = uiDriverProvider()
            ?: return ActionExecutionResult.ExecutionFailed("Accessibility service not connected for ui_scroll")
        val beforeHash = driver.computeScreenSignature()
        if (!driver.performUiScroll(direction)) {
            return ActionExecutionResult.ExecutionFailed("Scroll '$direction' failed")
        }
        driver.awaitSettled(maxWaitMs = 1500L)
        val changed = driver.computeScreenSignature() != beforeHash
        return if (changed) {
            ActionExecutionResult.Success("Scrolled $direction and screen updated", verified = true)
        } else {
            ActionExecutionResult.VerificationFailed("Scroll '$direction' dispatched but screen content did not change")
        }
    }

    private fun handleUiClickVerified(target: String): ActionExecutionResult {
        val driver = uiDriverProvider()
            ?: return ActionExecutionResult.ExecutionFailed("Accessibility service not connected for ui_click('$target')")
        val beforeHash = driver.computeScreenSignature()
        val beforePkg = driver.activePackageName()
        val clickStartMs = System.currentTimeMillis()

        // Ordered click strategy: ACTION_CLICK on clickable node -> dispatchGesture coordinate tap -> Shizuku
        val nodeOutcome = driver.performNodeClick(target)
        val outcome: UiClickOutcome = if (nodeOutcome is UiClickOutcome.Dispatched) {
            nodeOutcome
        } else {
            val gestureOutcome = driver.performGestureTap(target)
            if (gestureOutcome is UiClickOutcome.Dispatched) {
                gestureOutcome
            } else {
                val shizukuOutcome = driver.performShizukuTap(target)
                if (shizukuOutcome is UiClickOutcome.Dispatched) {
                    shizukuOutcome
                } else {
                    val nonNull = listOfNotNull(nodeOutcome, gestureOutcome, shizukuOutcome)
                    if (nonNull.isNotEmpty()) {
                        nonNull.firstOrNull { it is UiClickOutcome.Failed } ?: nonNull.first()
                    } else {
                        driver.performUiClickVerified(target)
                    }
                }
            }
        }

        return when (outcome) {
            is UiClickOutcome.TargetNotFound -> ActionExecutionResult.TargetNotFound(outcome.target)
            is UiClickOutcome.Failed -> ActionExecutionResult.ExecutionFailed(outcome.reason)
            is UiClickOutcome.Dispatched -> {
                driver.awaitSettled(maxWaitMs = 1500L)
                val elapsedMs = System.currentTimeMillis() - clickStartMs
                if (elapsedMs < 300L) {
                    runCatching { Thread.sleep(300L - elapsedMs) }
                }
                val afterHash = driver.computeScreenSignature()
                val afterPkg = driver.activePackageName()
                val changed = outcome.stateToggled ||
                    afterHash != beforeHash ||
                    afterPkg != beforePkg
                if (changed) {
                    ActionExecutionResult.Success(outcome.detail, verified = true)
                } else {
                    ActionExecutionResult.VerificationFailed(
                        "Click on '$target' dispatched but screen hash, package, and state remained unchanged"
                    )
                }
            }
        }
    }

    private fun handleUiTypeVerified(cmd: ActionCommand): ActionExecutionResult {
        val driver = uiDriverProvider()
            ?: return ActionExecutionResult.ExecutionFailed("Accessibility service not connected for ui_type")
        val argsObj = cmd.args as? JsonObject
        val text = cmd.target?.takeIf { it.isNotBlank() }
            ?: argsObj?.get("text")?.jsonPrimitive?.contentOrNull
            ?: ""
        val targetField = argsObj?.get("field")?.jsonPrimitive?.contentOrNull
            ?: argsObj?.get("id")?.jsonPrimitive?.contentOrNull
        val pressEnter = argsObj?.get("enter")?.jsonPrimitive?.booleanOrNull ?: false

        return when (val outcome = driver.performUiTypeVerified(text, targetField = targetField, pressEnter = pressEnter)) {
            is UiTypeOutcome.TargetNotFound -> ActionExecutionResult.TargetNotFound(outcome.target)
            is UiTypeOutcome.Failed -> ActionExecutionResult.ExecutionFailed(outcome.reason)
            is UiTypeOutcome.Typed -> {
                if (text.isNotEmpty() && !outcome.actualText.contains(text, ignoreCase = true)) {
                    ActionExecutionResult.VerificationFailed(
                        "Typed '$text' but node text '${outcome.actualText}' does not reflect input"
                    )
                } else {
                    ActionExecutionResult.Success(outcome.detail, verified = true)
                }
            }
        }
    }
}
