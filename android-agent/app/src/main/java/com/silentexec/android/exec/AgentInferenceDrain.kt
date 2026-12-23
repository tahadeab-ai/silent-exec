package com.silentexec.android.exec

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * The Agent's tracked owner may finish its UI as soon as Stop/timeout is reported,
 * but must not release runtime ownership until its synchronous inference worker
 * has actually terminated. Native code may ignore interruption.
 * Call only on the background Agent owner, never the UI thread.
 */
internal fun shutdownAgentInferenceAndDrain(worker: ExecutorService) {
    worker.shutdownNow()
    var interrupted = false
    try {
        while (!worker.isTerminated) {
            try {
                worker.awaitTermination(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
