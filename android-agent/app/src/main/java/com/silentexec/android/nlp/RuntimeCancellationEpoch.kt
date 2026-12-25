package com.silentexec.android.nlp

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong

/**
 * A request keeps its original cancellation generation and logical owner
 * predicate. Starting a later request never resets a cancelled older ticket.
 * The caller checks this fence before native invocation and after actual drain.
 */
internal class RuntimeCancellationEpoch {
    private val epoch = AtomicLong(0L)

    fun begin(ownerCancelled: () -> Boolean): Request {
        val started = epoch.get()
        return Request { epoch.get() != started || ownerCancelled() }
    }

    fun cancel() {
        epoch.incrementAndGet()
    }

    internal class Request(private val cancelled: () -> Boolean) {
        fun isCancelled(): Boolean = cancelled()

        fun requireActive() {
            if (isCancelled()) throw CancellationException("LiteRT-LM generation cancelled")
        }
    }
}
