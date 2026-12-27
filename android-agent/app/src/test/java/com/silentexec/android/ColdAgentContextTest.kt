package com.silentexec.android

import com.silentexec.android.nlp.OnDeviceLlamaEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColdAgentContextTest {
    @Test
    fun coldAgentRequestsBoundedContextAndDefersChatBudgetUntilExplicitRestore() {
        val runtime = OnDeviceLlamaEngine(context = null)
        runtime.configuredContextSize = 32768
        runtime.activeRuntimeCtx = 32768
        val requests = mutableListOf<Int>()
        assertTrue(runtime.loadAgentModelAtBoundedContext(
            loadAtContext = { requests.add(it); true },
            readNativeContext = { 2048 }
        ).isSuccess)
        assertEquals(listOf(4096), requests)
        assertEquals(32768, runtime.configuredContextSize)
        assertEquals(2048, runtime.activeRuntimeCtx)
        assertTrue(runtime.hasPendingChatContextRestore())

        var restoreCalls = 0
        assertFalse(runtime.restoreChatContextAfterAgent { requested, _ ->
            restoreCalls++
            assertEquals(32768, requested)
            Result.failure(IllegalStateException("Synthetic no-fit RAM"))
        })
        assertTrue(runtime.hasPendingChatContextRestore())
        assertEquals(2048, runtime.activeRuntimeCtx)
        assertEquals(32768, runtime.configuredContextSize)
        assertTrue(runtime.restoreChatContextAfterAgent { requested, quant ->
            restoreCalls++
            runtime.reloadContextConfig(requested, quant) { _, _ -> 6144 to "Fixture budget" }
        })
        assertEquals(2, restoreCalls)
        assertEquals(32768, runtime.configuredContextSize)
        assertEquals(6144, runtime.activeRuntimeCtx)
        assertFalse(runtime.hasPendingChatContextRestore())
    }

    @Test
    fun boundedLoadRequiresVerifiedContextAndNeverUpsizesSmallRequest() {
        val runtime = OnDeviceLlamaEngine(context = null)
        runtime.configuredContextSize = 1024
        val requests = mutableListOf<Int>()
        for (actual in listOf<Int?>(null, 0, 4097)) {
            assertTrue(runtime.loadAgentModelAtBoundedContext(
                loadAtContext = { requests.add(it); true },
                readNativeContext = { actual }
            ).isFailure)
            assertTrue(runtime.hasPendingChatContextRestore())
        }
        assertTrue(runtime.loadAgentModelAtBoundedContext(
            loadAtContext = { requests.add(it); false },
            readNativeContext = { error("Failed load must not be admitted") }
        ).isFailure)
        assertTrue(runtime.loadAgentModelAtBoundedContext(
            loadAtContext = { requests.add(it); true },
            readNativeContext = { 1024 }
        ).isSuccess)
        assertEquals(List(5) { 1024 }, requests)
        assertEquals(1024, runtime.configuredContextSize)
        assertEquals(1024, runtime.activeRuntimeCtx)
    }
}
