package com.silentexec.android

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source contract for fail-closed native token-loop failures. This is not a
 * native fault-injection test and never loads a model or performs an action.
 */
class NativeGenerationFailureContractTest {
    private fun source(relative: String): String = sequenceOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
        File("android-agent/app/src/main/$relative")
    ).firstOrNull { it.isFile }?.readText()
        ?: error("Cannot locate $relative")

    @Test
    fun nativeTokenAllocationAndDecodeFailuresNeverReturnPartialSuccess() {
        val jni = source("cpp/llama_jni.cpp")
        val tokenBatch = "llama_batch gen_batch = llama_batch_init(1, 0, 1);"
        assertTrue(jni.contains(tokenBatch))
        val gen = jni.substringAfter(tokenBatch)
        assertTrue(gen.contains("if (decode_res != 0)"))
        val allocation = gen.substringBefore("gen_batch.token[0] = new_token;")
        val decode = gen.substringAfter("if (decode_res != 0)")
            .substringBefore("g_cached_tokens.push_back(new_token);")
        fun failClosed(block: String, message: String) {
            val release = block.indexOf("clear_kv_cache_locked();")
            val cancellationCheck = block.indexOf("if (cancelled())")
            val cancelledReturn = block.indexOf("""return "{\"error\":\"Generation cancelled\"}";""")
            val errorReturn = block.indexOf("""return "{\"error\":\"$message\"}";""")
            assertTrue("Clear KV and prefer cancellation before returning $message",
                release >= 0 && cancellationCheck > release &&
                    cancelledReturn > cancellationCheck && errorReturn > cancelledReturn)
            assertFalse("Failure must not break into partial output success", block.contains("break;"))
        }
        assertTrue("Allocation failure releases batch", allocation.contains("llama_batch_free(gen_batch);"))
        failClosed(allocation, "Failed to allocate token batch")
        failClosed(decode, "Token decode failed")
        val decodeCall = gen.indexOf("int decode_res = llama_decode")
        val decodeFree = gen.indexOf("llama_batch_free(gen_batch);", decodeCall)
        assertTrue("Decode releases batch before checking result",
            decodeCall >= 0 && decodeFree > decodeCall && decodeFree < gen.indexOf("if (decode_res != 0)"))
    }

    @Test
    fun kotlinConsumersRejectStructuredNativeFailureBeforeSuccessfulReturn() {
        val kotlin = source("java/com/silentexec/android/nlp/OnDeviceLlamaEngine.kt")
        val agent = kotlin.substringAfter("internal fun inferPlanOrActionJsonCancellable(")
            .substringBefore("Streams chat tokens")
        val nativeReject = agent.indexOf("""if (rawOutput.startsWith("{\"error\":"))""")
        assertTrue("Raw agent path rejects error JSON before returning output",
            nativeReject >= 0 && agent.indexOf("throw IllegalStateException(rawOutput)", nativeReject) > nativeReject)
        val parsedAgent = kotlin.substringAfter("override fun inferActionCommand(")
            .substringBefore("fun inferPlanOrActionJson(")
        val firstReject = parsedAgent.indexOf("failOnNativeActionError(rawOutput)")
        val retrySelect = parsedAgent.indexOf("PromptFormatter.selectAgentNonThinkingRetryPrompt(")
        val retryReject = parsedAgent.indexOf("failOnNativeActionError(rawOutput)", firstReject + 1)
        val firstParse = parsedAgent.indexOf("PromptFormatter.parsePlanOrSingleAction(rawOutput)")
        assertTrue("Parsed agent must reject native error before attempting repair or parse",
            firstReject >= 0 && retrySelect > firstReject && retryReject > retrySelect && firstParse > retryReject)
        assertTrue("Fallback must also reject native error before parse",
            parsedAgent.indexOf("failOnNativeActionError(fallbackOutput)") in 1 until
                parsedAgent.indexOf("PromptFormatter.parsePlanOrSingleAction(fallbackOutput)"))
        assertTrue("Streaming terminal path rejects native failure",
            kotlin.contains("""if (raw.startsWith("{\"error\":"))""") &&
                kotlin.contains("throw IllegalStateException(raw)"))
    }
}
