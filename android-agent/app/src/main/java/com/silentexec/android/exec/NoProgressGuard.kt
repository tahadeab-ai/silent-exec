package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import kotlinx.serialization.json.JsonElement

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
        val children: List<ActionKey>,
        val platform: Platform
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
            command.effectiveBatchActions().orEmpty().map(::key), command.platform)
    }

    private companion object {
        const val MAX_REJECTED = 8
        val INDEX = Regex("""^\[?#?([0-9]+)]?$""")
    }
}
