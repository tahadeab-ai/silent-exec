package com.silentexec.android.nlp

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

class RuntimeCancellationEpochTest {
    private fun assertCancelled(request: RuntimeCancellationEpoch.Request) {
        assertTrue(request.isCancelled())
        try {
            request.requireActive()
            fail("Cancelled request was admitted")
        } catch (_: CancellationException) {
            // No model invocation, owner remains cancelled.
        }
    }

    @Test fun stopBeforeRuntimeEntryCannotBeResetByLateAgentWorker() {
        val gate = RuntimeCancellationEpoch()
        val ownerCancelled = AtomicBoolean(false)
        // Outer Agent worker has passed its first request check.
        assertFalse(ownerCancelled.get())
        ownerCancelled.set(true)
        gate.cancel()
        // Worker reaches the runtime only after Stop. A fresh epoch is not
        // sufficient; the logical request's cancellation still rejects it.
        val late = gate.begin(ownerCancelled::get)
        assertCancelled(late)
    }

    @Test fun stopBetweenRuntimeAdmissionAndNativeInvocationRejectsTicket() {
        val gate = RuntimeCancellationEpoch()
        val ownerCancelled = AtomicBoolean(false)
        val request = gate.begin(ownerCancelled::get)
        request.requireActive() // before queueing on the runtime dispatcher
        gate.cancel() // before the dispatcher actually invokes native code
        assertCancelled(request)
    }

    @Test fun laterRequestCannotClearCancellationOrPublishStaleTokens() {
        val gate = RuntimeCancellationEpoch()
        val old = gate.begin { false }
        val published = mutableListOf<String>()
        fun callback(request: RuntimeCancellationEpoch.Request, token: String) {
            if (!request.isCancelled()) published += token
        }
        callback(old, "old accepted")
        gate.cancel()
        val new = gate.begin { false }
        new.requireActive()
        callback(old, "stale")
        callback(new, "new accepted")
        assertEquals(listOf("old accepted", "new accepted"), published)
        assertCancelled(old)
        gate.cancel()
        assertCancelled(new)
    }

    @Test fun logicalOwnerCancellationAfterAdmissionAlsoBlocksFinalResult() {
        val gate = RuntimeCancellationEpoch()
        val ownerCancelled = AtomicBoolean(false)
        val request = gate.begin(ownerCancelled::get)
        request.requireActive()
        ownerCancelled.set(true)
        assertCancelled(request)
    }
}
