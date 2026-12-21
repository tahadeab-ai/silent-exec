package com.silentexec.android.ui

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val MODEL_PREPARATION_WAIT_MS = 90_000L

// Bound the caller's wait, not the native operation. A shared single worker stays
// occupied until an in-flight load actually returns, even after timeout.
internal suspend fun awaitAgentModelLoad(
    executor: ExecutorService,
    timeoutMs: Long = MODEL_PREPARATION_WAIT_MS,
    load: () -> Boolean
): Boolean = withTimeoutOrNull(timeoutMs) { awaitSubmittedLoad(executor, load) } ?: false

private suspend fun awaitSubmittedLoad(executor: ExecutorService, load: () -> Boolean): Boolean =
    suspendCancellableCoroutine { continuation ->
        try {
            val task = executor.submit {
                val ready = try {
                    load()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (_: Exception) {
                    false
                }
                continuation.resume(ready)
            }
            // Cancels the wait and best-effort interrupts the worker, not a promise about native code.
            continuation.invokeOnCancellation { task.cancel(true) }
        } catch (_: RejectedExecutionException) {
            continuation.resume(false)
        }
    }

internal suspend fun runAgentWhenModelIsReady(prepare: suspend () -> Boolean, run: () -> Unit): Boolean {
    currentCoroutineContext().ensureActive()
    val ready = prepare()
    currentCoroutineContext().ensureActive()
    if (!ready) return false
    run()
    return true
}
