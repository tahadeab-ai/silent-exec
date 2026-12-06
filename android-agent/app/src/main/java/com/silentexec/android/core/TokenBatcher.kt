package com.silentexec.android.core

/**
 * Buffers incoming streamed tokens in a [StringBuilder] and flushes UI state
 * at a [flushIntervalMs] (default 60ms) cadence, or immediately via [flushNow].
 */
class TokenBatcher(
    private val flushIntervalMs: Long = DEFAULT_CADENCE_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onFlush: (accumulatedBatch: String) -> Unit
) {
    private val lock = Any()
    private val buffer = StringBuilder()
    private var lastFlushMs: Long = 0L

    fun append(token: String) {
        if (token.isEmpty()) return
        val toEmit: String?
        synchronized(lock) {
            buffer.append(token)
            val now = nowMs()
            if (lastFlushMs == 0L) {
                lastFlushMs = now
            }
            if (now - lastFlushMs >= flushIntervalMs) {
                toEmit = buffer.toString()
                buffer.setLength(0)
                lastFlushMs = now
            } else {
                toEmit = null
            }
        }
        if (toEmit != null) {
            onFlush(toEmit)
        }
    }

    fun flushNow() {
        val toEmit: String?
        synchronized(lock) {
            if (buffer.isEmpty()) {
                toEmit = null
            } else {
                toEmit = buffer.toString()
                buffer.setLength(0)
                lastFlushMs = nowMs()
            }
        }
        if (toEmit != null) {
            onFlush(toEmit)
        }
    }

    companion object {
        const val DEFAULT_CADENCE_MS = 60L
    }
}
