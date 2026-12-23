package com.silentexec.android.ui

import java.util.concurrent.atomic.AtomicReference

/**
 * Identifies the only Chat request allowed to publish into retained UI state.
 * Begin/cancel/finish and UI mutation run on the main thread; worker checks
 * are thread-safe and are revalidated again when posted callbacks run.
 */
internal class ChatRequestFence {
    private val active = AtomicReference<String?>(null)

    fun begin(requestId: String) {
        active.set(requestId)
    }

    fun isCurrent(requestId: String): Boolean = active.get() == requestId
    fun hasActive(): Boolean = active.get() != null
    fun finish(requestId: String): Boolean {
        val current = active.get()
        return current == requestId && active.compareAndSet(current, null)
    }
    fun cancel(): Boolean = active.getAndSet(null) != null
}
