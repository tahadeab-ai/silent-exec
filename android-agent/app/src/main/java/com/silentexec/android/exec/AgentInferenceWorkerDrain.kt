package com.silentexec.android.exec

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Retain the caller's runtime lease until all submitted inference work returns.
 * A cancelled Future is not evidence that its synchronous worker has drained.
 * The caller must be a background owner, not the UI thread. Do not interrupt
 * a worker that may be waiting for native work on another dispatcher.
 */
internal fun drainAgentInferenceWorker(worker: ExecutorService) {
    worker.shutdown()
    var restoreInterrupt = Thread.interrupted()
    try {
        while (!worker.isTerminated) {
            try {
                worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                // Cancellation of the waiter is not cancellation of native work.
                restoreInterrupt = true
            }
        }
    } finally {
        if (restoreInterrupt) Thread.currentThread().interrupt()
    }
}
