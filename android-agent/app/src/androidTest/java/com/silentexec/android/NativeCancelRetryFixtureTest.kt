package com.silentexec.android

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Actual pinned local model: deterministic cancellation at the first real JNI token.
 * Not a UI Stop or Agent task test. No raw prompt/output content is logged.
 */
class NativeCancelRetryFixtureTest {
    @Test
    fun nativeCancelFromActualCallbackThenRetryWithoutReload() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("nativeCancelFixture"))
        assertNull(SilentExecAccessibilityService.get())
        val target = File(inst.targetContext.filesDir, "ci-chat-retry.gguf")
        assertTrue(target.isFile && OnDeviceLlamaEngine.isNativeLoaded)
        val hash = MessageDigest.getInstance("SHA-256")
        target.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                hash.update(buffer, 0, n)
            }
        }
        assertEquals("bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169",
            hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        val runtime = OnDeviceLlamaEngine(inst.targetContext)
        runtime.configuredContextSize = 2048
        runtime.configuredKvQuant = KvCacheQuant.FP16
        runtime.setModelFile(target, 2)
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("native_cancel_retry", stage) })
        try {
            runtime.loadModelOnCurrentWorker(target, 2).getOrThrow()
            assertTrue(runtime.isLoadedFor(target))
            val family = PromptFormatter.detectFamily(runtime.getEmbeddedChatTemplate(), runtime.getConfiguredModelName())
            fun prompt(text: String) = PromptFormatter.buildMultiTurnPromptForFamily(
                family = family, systemPrompt = "Answer briefly.", history = emptyList(),
                currentUserQuery = text, enableThinking = false, contextLimitTokens = 2048
            )
            val greeting = prompt("Say hello in one short sentence.")
            var warmTokens = 0
            val warm = runtime.generateChatStream(greeting, maxTokens = 64, temperature = 0f, expectAraReason = false) {
                warmTokens++
            }.getOrThrow()
            assertTrue("No real warm tokens", warmTokens > 0 && warm.isNotBlank())
            evidence("warm_actual_reply")
            var cancelledTokens = 0
            val cancelled = runtime.generateChatStream(greeting, maxTokens = 64, temperature = 0f, expectAraReason = false) {
                cancelledTokens++
                if (cancelledTokens == 1) runtime.cancel()
            }
            assertEquals("Cancellation test must receive a real callback", 1, cancelledTokens)
            assertTrue("Native cancellation did not return a cancellation failure", cancelled.isFailure)
            assertEquals("تم إيقاف التوليد المحلي", cancelled.exceptionOrNull()?.message)
            assertTrue("Cancel must retain the loaded model", runtime.isLoadedFor(target))
            evidence("native_cancel_at_callback")
            var retryTokens = 0
            val reply = runtime.generateChatStream(prompt("Say goodbye in one short sentence."),
                maxTokens = 64, temperature = 0f, expectAraReason = false) { retryTokens++ }.getOrThrow()
            assertTrue("Second native generation did not return tokens", retryTokens > 0 && reply.isNotBlank())
            assertTrue(runtime.isLoadedFor(target))
            assertNull(SilentExecAccessibilityService.get())
            evidence("actual_retry_same_loaded_model")
        } finally {
            runtime.unload()
        }
        assertFalse(runtime.isLoadedFor(target))
    }
}
