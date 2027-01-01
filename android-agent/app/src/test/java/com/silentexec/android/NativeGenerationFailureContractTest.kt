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
        val generation = jni.substringAfter("static std::string run_generation_with_context_locked(")
            .substringBefore("// Existing callers use the same context/cache/error and abort state as before.")
        assertTrue(generation.contains(tokenBatch))
        val gen = generation.substringAfter(tokenBatch)
        assertTrue(gen.contains("if (decode_res != 0)"))
        assertTrue(gen.contains("cached_tokens.push_back(new_token);"))
        val allocation = gen.substringBefore("gen_batch.token[0] = new_token;")
        val decode = gen.substringAfter("if (decode_res != 0)")
            .substringBefore("cached_tokens.push_back(new_token);")
        fun failClosed(block: String, message: String) {
            val release = block.indexOf("clear_context_cache_locked(context, cached_tokens);")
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
    fun isolatedProposalGenerationDoesNotUseSharedCacheErrorOrDebugProbe() {
        val jni = source("cpp/llama_jni.cpp")
        val clear = jni.substringAfter("static void clear_context_cache_locked(")
            .substringBefore("static void clear_kv_cache_locked(")
        assertTrue("Explicit cache and context are cleared together",
            clear.contains("cached_tokens.clear();") && clear.contains("llama_get_memory(ctx)") &&
                clear.contains("llama_memory_clear(mem, true);"))
        assertFalse("Context-specific clearing must not use shared cache/context",
            clear.contains("g_cached_tokens") || clear.contains("g_ctx"))

        val generation = jni.substringAfter("static std::string run_generation_with_context_locked(")
            .substringBefore("// Existing callers use the same context/cache/error and abort state as before.")
        assertTrue("Shared debug prefill is legacy-only",
            generation.contains("if (!strict_proposal) {\n                    DebugPrefillProbeScope probe_scope;") &&
                generation.contains("if (!strict_proposal && decode_res == 2) {\n                int returned = ProbeReturnedAbort;\n                g_abort_probe_state.compare_exchange_strong(returned, ProbeDecodeAborted);"))
        assertTrue("No other debug probe writes inside generation",
            Regex("g_abort_probe_state").findAll(generation).count() == 1 &&
                Regex("DebugPrefillProbeScope").findAll(generation).count() == 1)
        assertFalse("Generation must operate on the supplied cache, context, error and abort state",
            listOf("g_ctx", "g_cached_tokens", "g_last_error", "g_generation_abort", "clear_kv_cache_locked()")
                .any { generation.contains(it) })
        val legacy = jni.substringAfter("static std::string run_generation_locked(")
            .substringBefore("JNIEXPORT jbyteArray JNICALL")
        assertTrue("Legacy callers retain their original shared state and debug behavior",
            legacy.contains("g_ctx, g_cached_tokens, g_last_error, g_generation_abort, false);"))
        val privateAbort = jni.substringAfter("static bool proposal_abort_callback(")
            .substringBefore("// The Kotlin memory admission")
        assertTrue(privateAbort.contains("state->should_abort(g_cancel_epoch)"))
        assertFalse("Private abort reads only its own state and the process cancellation epoch",
            privateAbort.contains("g_abort_probe_state") || privateAbort.contains("g_generation_abort") ||
                privateAbort.contains("g_abort_probe_prefill"))
        val proposal = jni.substringAfter("Java_com_silentexec_android_nlp_OnDeviceLlamaEngine_nativeGenerateIsolatedProposalAtEpoch(")
            .substringBefore("} // extern \"C\"")
        assertTrue("Proposal uses only private state for the actual generation",
            proposal.contains("params.abort_callback = proposal_abort_callback;") &&
                proposal.contains("params.abort_callback_data = &private_abort;") &&
                proposal.contains("private_context.get(), private_cache, private_error, private_abort, true);") &&
                proposal.contains("private_context.reset();"))
        assertFalse("Proposal must not clear or directly use shared cache, error or debug probe",
            listOf("g_cached_tokens", "g_last_error", "g_generation_abort", "g_abort_probe_state",
                "g_abort_probe_prefill", "clear_kv_cache_locked()").any { proposal.contains(it) })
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
