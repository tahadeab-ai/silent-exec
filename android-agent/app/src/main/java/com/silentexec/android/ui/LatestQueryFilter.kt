package com.silentexec.android.ui

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Only the latest drawer query/snapshot may publish. Filtering happens on
 * the supplied worker, but revision checks and publication are atomic with
 * new submissions (including clearing the search) and final teardown.
 */
internal class LatestQueryFilter<T>(
    private val executor: Executor,
    private val matches: (T, String) -> Boolean,
    private val publish: (List<T>) -> Unit
) {
    private val lock = Any()
    private var revision = 0L
    private var closed = false

    fun submit(items: List<T>, query: String) {
        val snapshot = items.toList()
        val normalized = query.trim().lowercase()
        val submitted = synchronized(lock) {
            if (closed) return
            val id = ++revision
            if (normalized.isEmpty()) {
                publish(snapshot)
                return
            }
            id
        }
        try {
            executor.execute {
                // Skip stale queued work before searching message bodies.
                if (!synchronized(lock) { !closed && revision == submitted }) return@execute
                val filtered = snapshot.filter { matches(it, normalized) }
                synchronized(lock) {
                    if (!closed && revision == submitted) publish(filtered)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The owning ViewModel may have shut down its worker after admission.
            // Do not publish a stale/unfiltered result or crash during teardown.
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            revision++
        }
    }
}
