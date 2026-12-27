package com.silentexec.android.ui

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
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
): Boolean = awaitLocalModelPreparation(executor, timeoutMs, load) == LocalModelPreparation.READY

internal enum class LocalModelPreparation { READY, UNAVAILABLE, TIMED_OUT }

/** Keep the actual diagnostic preparation worker reserved until it really exits.
 * A timed-out waiter or destroyed Activity must not allow another Agent to
 * overtake a native load that ignored interruption.
 */
internal suspend fun awaitTrackedDiagnosticModelLoad(
    executor: ExecutorService,
    work: AgentModelWork,
    timeoutMs: Long = MODEL_PREPARATION_WAIT_MS,
    load: () -> Boolean
): Boolean = awaitTrackedLocalModelPreparation(executor, work, timeoutMs, load = load) == LocalModelPreparation.READY

internal suspend fun awaitTrackedLocalModelPreparation(
    executor: ExecutorService,
    work: AgentModelWork,
    timeoutMs: Long = MODEL_PREPARATION_WAIT_MS,
    onPreparationDrained: () -> Unit = {},
    load: () -> Boolean
): LocalModelPreparation {
    val lease = CompletableDeferred<Unit>()
    val phase = AtomicInteger(0) // 0 queued, 1 executing, 2 finished/cancelled
    if (!work.track(lease)) {
        onPreparationDrained()
        return LocalModelPreparation.UNAVAILABLE
    }
    fun releaseLease() {
        try {
            onPreparationDrained()
        } finally {
            lease.complete(Unit)
        }
    }
    return try {
        awaitLocalModelPreparation(executor, timeoutMs) {
            if (!phase.compareAndSet(0, 1)) {
                false
            } else {
                try {
                    load()
                } finally {
                    phase.set(2)
                    releaseLease()
                }
            }
        }
    } finally {
        // Release a cancelled request that never reached the worker. If the
        // worker started, only its own finally may release the lease.
        if (phase.compareAndSet(0, 2)) releaseLease()
    }
}

internal suspend fun awaitLocalModelPreparation(
    executor: ExecutorService,
    timeoutMs: Long = MODEL_PREPARATION_WAIT_MS,
    load: () -> Boolean
): LocalModelPreparation = when (withTimeoutOrNull(timeoutMs) { awaitSubmittedLoad(executor, load) }) {
    true -> LocalModelPreparation.READY
    false -> LocalModelPreparation.UNAVAILABLE
    null -> LocalModelPreparation.TIMED_OUT
}

private suspend fun awaitSubmittedLoad(executor: ExecutorService, load: () -> Boolean): Boolean =
    suspendCancellableCoroutine { continuation ->
        try {
            val task = executor.submit {
                val ready = try {
                    load()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (_: Throwable) {
                    // A native linkage/initialization Error must also complete the waiter.
                    false
                }
                continuation.resume(ready)
            }
            // Cancel the queued request/wait, not a running native-dispatch
            // waiter. Interrupting runBlocking can return before the native
            // operation on its dispatcher has actually finished.
            continuation.invokeOnCancellation { task.cancel(false) }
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
