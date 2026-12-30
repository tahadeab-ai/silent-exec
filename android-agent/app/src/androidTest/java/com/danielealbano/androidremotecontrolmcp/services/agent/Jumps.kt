/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); hard-disable replay/back-out. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How a jump back to a place of the map went. */
internal enum class Landing {
    /** The recorded way was replayed from the app's first screen. */
    REPLAYED,

    /** A short way back was walked with the back key, which is quick but not certain. */
    WALKED,

    /** The way could not be replayed; the back key was pressed once for each level up the map. */
    BACKED_OUT,

    /** The task has not been to the place, and it is not above where the phone is. */
    UNKNOWN_PLACE,

    FAILED,
    ;

    val landed: Boolean get() = this == REPLAYED || this == WALKED || this == BACKED_OUT
}

/**
 * Takes the phone back to a place of the [tree] with `task_goto`. When the caller knows how many
 * screens were opened since the place (back to the list after reading an item), that many
 * presses of the back key do it, as a person would; otherwise the recorded way is replayed. If
 * `task_goto` cannot help at all, the known number of presses is made directly.
 */
internal class Jumps(
    private val tools: AgentTools,
    private val tree: TaskTree,
) {
    private var walkedBackTo = ""

    /** What the phone said when the last jump failed. */
    var failure = ""
        private set

    /** How many screens the last [Landing.BACKED_OUT] went back. */
    var levels = 0
        private set

    /** The app was started over: no short walk back is pending a check. */
    fun forget() {
        walkedBackTo = ""
    }

    /** SilentExec proof never replays recorded navigation or issues batch Back. */
    suspend fun to(path: String, back: Int): Landing {
        failure = "Replay is disabled"
        levels = 0
        return Landing.FAILED
    }

    companion object {
        const val TASK_GOTO = "task_goto"
        const val WENT = "status: done"
        private const val WENT_BACK = "went back"
        private const val PRESS_BACK = "press_back"
        private const val MOST_LEVELS_BACK = 3
    }
}
