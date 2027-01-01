package com.silentexec.android

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Native entry rejection only, in an opt-in disposable process with no
 * model. Reflection reaches this one private JNI entry to avoid adding a
 * production test hook. No model, app action, weight staging, network, or
 * native state mutation is requested.
 */
class IsolatedProposalNativeDenialFixtureTest {
    @Test fun absentModelAndMalformedAdmissionDenyWithoutChangingNativeState() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("proposalNativeFixture") == "true")
        assertTrue(BuildConfig.DEBUG)
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)
        val engine = OnDeviceLlamaEngine(inst.targetContext)
        val path = "/synthetic-proposal-not-loaded.gguf"
        try {
            assertFalse("A fresh disposable native process must have no model", engine.nativeIsLoaded())
            assertEquals(0, engine.nativeGetActiveCtx())
            assertEquals(0L, engine.nativeGetLoadedModelGeneration(path))
            val errorBefore = engine.nativeGetLastError()
            val probeBefore = engine.nativePrefillAbortProbeStateForTest()
            val epochMethod = OnDeviceLlamaEngine::class.java
                .getDeclaredMethod("nativeGetCancellationEpoch").apply { isAccessible = true }
            val epoch = epochMethod.invoke(engine) as Long
            assertTrue(epoch > 0)
            val entry = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
                "nativeGenerateIsolatedProposalAtEpoch",
                String::class.java, Integer.TYPE, Integer.TYPE, String::class.java,
                java.lang.Long.TYPE, Integer.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE
            ).apply { isAccessible = true }
            fun deny(prompt: String = "Synthetic proposal only", stage: Int = 0,
                     count: Int = 1, expectedPath: String = path,
                     generation: Long = 1L, context: Int = 4096, free: Long = 2048L,
                     cancelEpoch: Long = epoch) {
                val bytes = entry.invoke(engine, prompt, stage, count, expectedPath,
                    generation, context, free, cancelEpoch) as ByteArray
                assertTrue("Native rejection must be exact and generic",
                    bytes.contentEquals("{\"error\":\"Proposal unavailable\"}".toByteArray(Charsets.UTF_8)))
                assertFalse(engine.nativeIsLoaded())
                assertEquals(0, engine.nativeGetActiveCtx())
                assertEquals(0L, engine.nativeGetLoadedModelGeneration(path))
                assertTrue("Shared native error must not be modified", errorBefore == engine.nativeGetLastError())
                assertEquals(probeBefore, engine.nativePrefillAbortProbeStateForTest())
                assertEquals(epoch, epochMethod.invoke(engine) as Long)
            }
            deny()
            deny(stage = 1)
            deny(stage = -1)
            deny(stage = 2)
            deny(count = 0)
            deny(count = 9)
            deny(prompt = "")
            deny(prompt = "x".repeat(2049))
            deny(expectedPath = "")
            deny(expectedPath = "x".repeat(4097))
            deny(generation = 0L)
            deny(context = 1023)
            deny(context = 4097)
            deny(free = 1535L)
            deny(cancelEpoch = 0)
            deny(cancelEpoch = epoch + 1L)
            inst.sendStatus(2, Bundle().apply {
                putString("proposal_native_fixture", "exact_16_denials_no_model_or_shared_state_change")
            })
        } finally {
            // Local unused executor only; no model ownership was acquired.
            assertTrue(engine.closeAfterOwnerDrain().isSuccess)
        }
    }
}
