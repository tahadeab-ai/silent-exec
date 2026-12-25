package com.silentexec.android.ui

import com.silentexec.android.nlp.ProcessRuntimeOwnership
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** One process-wide native owner shared by every retained session VM. */
internal object SessionProcessRuntime {
    val gate = ProcessRuntimeOwnership()
    val cleanupExecutor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "session-runtime-cleanup").apply { isDaemon = true }
    }
}

/**
 * Connects one retained VM to the process gate. Synchronous UI admission is
 * performed on main; reservations are also allowed from preparation workers.
 * Retirement closes admission before cancellation, and holds one sentinel
 * until cancellation has returned so no cleanup races the stop request.
 */
internal class SessionRuntimeOwner(
    private val gate: ProcessRuntimeOwnership,
    private val cleanupExecutor: Executor
) {
    private val lock = Any()
    private var owner: ProcessRuntimeOwnership.Owner? = null
    @Volatile private var retired = false

    fun tryAcquire(): Boolean = synchronized(lock) {
        if (retired) return false
        val current = owner
        if (current != null) return gate.isActive(current)
        owner = gate.tryAcquire()
        owner != null
    }

    fun isActive(): Boolean = synchronized(lock) {
        !retired && owner?.let(gate::isActive) == true
    }

    fun reserve(): ProcessRuntimeOwnership.Work? = synchronized(lock) {
        if (retired) null else owner?.let(gate::tryStartWork)
    }

    /** Reserve only while all ordinary native workers have actually drained. */
    fun reserveExclusive(): ProcessRuntimeOwnership.ExclusiveWork? = synchronized(lock) {
        if (retired) null else owner?.let(gate::tryStartExclusiveWork)
    }

    fun isExclusiveBusy(): Boolean = synchronized(lock) {
        owner?.let(gate::isExclusiveBusy) == true
    }

    /** Returns false on duplicate final retirement; no global call when unowned. */
    fun retire(
        cancelOwnedWork: () -> Unit,
        closeOwnedRuntimes: () -> Result<Unit>,
        completed: (Result<Unit>) -> Unit = {}
    ): Boolean {
        val current: ProcessRuntimeOwnership.Owner?
        val sentinel: ProcessRuntimeOwnership.Work?
        synchronized(lock) {
            if (retired) return false
            current = owner
            sentinel = current?.let(gate::tryStartRetirementHold)
            retired = true
        }
        if (current == null) {
            completed(Result.success(Unit))
            return true
        }
        checkNotNull(sentinel) { "Runtime owner was lost before retirement" }
        try {
            check(gate.beginRetirement(current) {
                try {
                    cleanupExecutor.execute {
                        val result = runCatching { closeOwnedRuntimes().getOrThrow() }
                        val released = gate.finishRetirement(current, result.isSuccess)
                        completed(if (result.isSuccess && !released)
                            Result.failure(IllegalStateException("Runtime owner could not be released"))
                        else result)
                    }
                } catch (failure: Throwable) {
                    // Keep the process gate closed if cleanup could not be
                    // scheduled; do not throw from a Job completion callback.
                    completed(Result.failure(failure))
                }
            }) { "Runtime retirement was not admitted" }
            cancelOwnedWork()
        } finally {
            // Must hold the sentinel throughout cancel, even if cancel throws.
            runCatching { sentinel.close() }.onFailure { completed(Result.failure(it)) }
        }
        return true
    }
}
