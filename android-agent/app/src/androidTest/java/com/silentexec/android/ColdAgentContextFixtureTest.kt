package com.silentexec.android

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColdAgentContextFixtureTest {
    @Test
    fun coldAgentContextDefersExplicitChatRestore() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertTrue(InstrumentationRegistry.getArguments().getString("coldAgentContextFixture") == "true")
        val fixture = File(inst.targetContext.filesDir, "ci-warm-gguf-a.gguf")
        assertTrue(fixture.isFile && OnDeviceLlamaEngine.isNativeLoaded)
        val runtime = OnDeviceLlamaEngine(inst.targetContext)
        try {
            verifyColdAgentContext(runtime, fixture) {
                inst.sendStatus(2, Bundle().apply { putString("cold_agent_context", it) })
            }
        } finally {
            runtime.unload()
        }
    }

    /** Cold preparation uses the real native backend; Stop cannot trigger restoration. */
    private fun verifyColdAgentContext(runtime: OnDeviceLlamaEngine, fixture: File, evidence: (String) -> Unit) {
        runtime.unload()
        runtime.configuredContextSize = 32768
        runtime.configuredKvQuant = KvCacheQuant.Q8_0
        runtime.setModelFile(fixture, 2)
        runtime.loadAgentModelOnCurrentWorker(fixture, 2).getOrThrow()
        assertTrue(runtime.isLoadedFor(fixture))
        val bounded = runtime.nativeGetActiveCtx()
        assertTrue(bounded in 1..4096)
        assertEquals(32768, runtime.configuredContextSize)
        assertTrue(runtime.hasPendingChatContextRestore())
        val generation = runtime.nativeGetLoadedModelGeneration(fixture.absolutePath)
        assertTrue(generation > 0L)
        runtime.cancel()
        assertEquals(generation, runtime.nativeGetLoadedModelGeneration(fixture.absolutePath))
        assertEquals(bounded, runtime.nativeGetActiveCtx())
        assertTrue(runtime.hasPendingChatContextRestore())

        assertTrue(runtime.restoreChatContextAfterAgent { requested, quant ->
            assertEquals(32768, requested)
            runtime.reloadContextConfig(requested, quant) { _, _ -> 6144 to "Fixture budget" }
        })
        assertEquals(32768, runtime.configuredContextSize)
        assertEquals(6144, runtime.nativeGetActiveCtx())
        assertFalse(runtime.hasPendingChatContextRestore())
        evidence("cold_agent_bounded_context_and_explicit_chat_restore")
    }

}
