package com.silentexec.android.ui

/**
 * Joins the outer Agent coroutine's lifetime to its actual preparation worker.
 * Stop/timeout ends the UI wait promptly but is not evidence the worker drained.
 * The callback runs once, when both owners have exited, before an outstanding
 * preparation lease can be released to a newer runtime owner.
 */
internal class AgentPhaseRetirement(private val retire: () -> Unit) {
    private val lock = Any()
    private var preparationPending = false
    private var outerDone = false
    private var retired = false

    fun beginPreparation() = synchronized(lock) {
        check(!outerDone && !preparationPending && !retired)
        preparationPending = true
    }

    fun preparationDrained() = synchronized(lock) {
        preparationPending = false
        retireIfReady()
    }

    fun outerFinished() = synchronized(lock) {
        outerDone = true
        retireIfReady()
    }

    private fun retireIfReady() {
        if (outerDone && !preparationPending && !retired) {
            retired = true
            retire()
        }
    }
}
