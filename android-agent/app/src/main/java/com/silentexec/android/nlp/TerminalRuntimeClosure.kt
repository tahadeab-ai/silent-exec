package com.silentexec.android.nlp

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * One final close per drained runtime instance, distinct from reusable unload.
 * It must be called on the process owner's cleanup worker, never on the UI
 * thread or the runtime's own executor. Failure is cached and stays fail-closed.
 */
internal class TerminalRuntimeClosure {
    @Volatile var started: Boolean = false
        private set
    private var result: Result<Unit>? = null

    @Synchronized
    fun close(vararg steps: () -> Unit): Result<Unit> {
        result?.let { return it }
        check(!started) { "Recursive runtime disposal" }
        started = true
        return runCatching { runAllRuntimeCleanupSteps(*steps) }.also { result = it }
    }
}

/** Attempt every cleanup even when an earlier resource cannot be closed. */
internal fun runAllRuntimeCleanupSteps(vararg steps: () -> Unit) {
    var firstFailure: Throwable? = null
    for (step in steps) {
        try {
            step()
        } catch (failure: Throwable) {
            val previous = firstFailure
            if (previous == null) firstFailure = failure
            else if (previous !== failure) previous.addSuppressed(failure)
        }
    }
    firstFailure?.let { throw it }
}

/** Wait for actual executor termination; an interrupted waiter isn't a drain. */
internal fun closeRuntimeDispatcherAfterDrain(
    dispatcher: ExecutorCoroutineDispatcher,
    executor: ExecutorService
) {
    dispatcher.close()
    var restoreInterrupt = Thread.interrupted()
    try {
        while (!executor.isTerminated) {
            try {
                executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                restoreInterrupt = true
            }
        }
    } finally {
        if (restoreInterrupt) Thread.currentThread().interrupt()
    }
}
