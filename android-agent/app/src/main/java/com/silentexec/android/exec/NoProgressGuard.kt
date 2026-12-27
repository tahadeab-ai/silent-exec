package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Per-mission memory of actions that did not make verified progress on one exact
 * observed window. Not persisted or logged. A new window/target set invalidates
 * the memory; a model changing its confidence/thought does not bypass it.
 */
internal class NoProgressGuard {
    private data class ActionKey(
        val action: ActionType,
        val target: String?,
        val folder: String?,
        val args: JsonElement?,
        val children: List<ActionKey>
    )

    private var observation: ScreenObservation? = null
    private val rejected = linkedSetOf<ActionKey>()

    fun observe(current: ScreenObservation) {
        // Copy collection containers so a caller cannot mutate the old evidence.
        val snapshot = current.copy(
            elements = current.elements.toList(),
            indexedTargets = current.indexedTargets?.toSet(),
            clickableTargets = current.clickableTargets?.toSet(),
            editableTargets = current.editableTargets?.toSet(),
            planningWindow = current.planningWindow?.let { it.copy(elements = it.elements.toList()) }
        )
        if (observation != snapshot) {
            observation = snapshot
            rejected.clear()
        }
    }

    fun clearAfterProgress() {
        rejected.clear()
    }

    fun hasRejected(command: ActionCommand): Boolean =
        keyOrNull(command)?.let(rejected::contains) ?: false

    fun recordRejected(command: ActionCommand) {
        val key = keyOrNull(command) ?: return
        // Recovery itself remains globally bounded; cap memory defensively.
        if (rejected.size >= MAX_REJECTED && key !in rejected) return
        rejected.add(key)
    }

    private fun keyOrNull(command: ActionCommand): ActionKey? = when (command.action) {
        // Repeated scrolling/waiting can be intentional even when a compressed
        // tree is unchanged. They retain the ordinary bounded recovery budget.
        ActionType.UI_SCROLL, ActionType.WAIT, ActionType.DONE, ActionType.REPLY -> null
        else -> key(command)
    }

    private fun key(command: ActionCommand): ActionKey {
        val action = if (command.action == ActionType.LAUNCH_APP) ActionType.OPEN_ANDROID_APP else command.action
        val children = command.effectiveBatchActions().orEmpty().map(::key)
        // This guard is used for Android Agent dispatch. The Android executor
        // and SafetyGate do not branch on command.platform, so that model
        // metadata must not create a new retry opportunity.
        if (action == ActionType.UI_TYPE) {
            effectiveTypeKey(command, children)?.let { return it }
        }
        val target = when (action) {
            ActionType.UI_CLICK -> command.target?.trim()?.let { value ->
                INDEX.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull()?.let { "#$it" } ?: value
            }
            ActionType.OPEN_ANDROID_APP -> command.target?.trim()?.lowercase(java.util.Locale.ROOT)
            else -> command.target
        }
        return ActionKey(action, target, if (action == ActionType.UI_CLICK) null else command.folder,
            // The executor's UI_CLICK path consumes only the target; changing
            // unused args cannot make the same attempted tap a new action.
            if (action == ActionType.UI_CLICK) null else command.args,
            children)
    }

    /**
     * Match AndroidActionExecutor.handleUiTypeVerified's actual argument
     * precedence/defaults and numeric field resolution. Preserve exact text
     * and non-numeric labels (including the special WhatsApp search field).
     * If a consumed argument is malformed, retain the original raw key
     * rather than confusing an exceptional executor path with a valid action.
     */
    private fun effectiveTypeKey(command: ActionCommand, children: List<ActionKey>): ActionKey? = runCatching {
        val args = command.args as? JsonObject
        val text = command.target?.takeIf { it.isNotBlank() }
            ?: args?.get("text")?.jsonPrimitive?.contentOrNull
            ?: ""
        val rawField = args?.get("field")?.jsonPrimitive?.contentOrNull
            ?: args?.get("id")?.jsonPrimitive?.contentOrNull
        val field = rawField?.takeIf { it.isNotBlank() }?.let { value ->
            INDEX.matchEntire(value.trim())?.groupValues?.get(1)?.toIntOrNull()?.let { "#$it" } ?: value
        }
        val enter = args?.get("enter")?.jsonPrimitive?.booleanOrNull ?: false
        ActionKey(ActionType.UI_TYPE, text, null,
            JsonObject(mapOf("field" to (field?.let { JsonPrimitive(it) } ?: JsonNull),
                "enter" to JsonPrimitive(enter))), children)
    }.getOrNull()

    private companion object {
        const val MAX_REJECTED = 8
        val INDEX = Regex("""^\[?#?([0-9]+)]?$""")
    }
}
