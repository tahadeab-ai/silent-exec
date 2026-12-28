package com.silentexec.android

import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.readStrictFp16KvMetadata
import java.io.File
import java.io.FileInputStream
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in actual single-model JNI loader exercise, no inference, Agent
 * actions, provider calls, model redistribution or artificial load failure. */
@RunWith(AndroidJUnit4::class)
class GgufFallbackCapFixtureTest {
    @Test fun actualSinglePinnedGgufAdmissionReuseAndUnload() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit single-model fixture only",
            InstrumentationRegistry.getArguments().getString("ggufCapFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        fun offline() = checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork == null
        check(offline())
        check(OnDeviceLlamaEngine.isNativeLoaded)
        val file = File(context.filesDir, "ci-gguf-cap-fixture.gguf")
        check(file.isFile && file.length() == 105_454_144L)
        // Host/device SHA-256 verified by workflow before instrumentation.
        // Test only the bounded real header, not another full model read.
        val strict = FileInputStream(file).use { readStrictFp16KvMetadata(it) }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("gguf_cap_fixture", value) })
        if (strict == null) evidence("STRICT_UNQUALIFIED_FP16_CAP_ZERO")
        else evidence("STRICT_METADATA_QUALIFIED_CAP_NOT_EXPOSED")

        val runtime = OnDeviceLlamaEngine(context)
        val requested = 2048
        val quant = KvCacheQuant.Q8_0
        runtime.configuredContextSize = requested
        runtime.configuredKvQuant = quant
        try {
            check(!runtime.isLoaded())
            runtime.setModelFile(file, threads = 2)
            val loaded = runtime.loadModel(file, threads = 2, nCtx = requested, kvQuant = quant)
            if (!loaded) {
                // A genuine natural admission/native refusal is a separate
                // outcome, never a successful load, warm or fallback claim.
                check(!runtime.isLoaded() && runtime.loadedKvRequest == null && runtime.loadedEffectiveKvQuant == null)
                runtime.releaseForBackendSwitch().getOrThrow()
                check(!runtime.nativeIsLoaded() && runtime.nativeGetActiveCtx() == 0)
                check(offline())
                evidence("NATURAL_DENIAL_ONLY_RELEASED")
                return
            }

            val approvalMessage = CrashDiagnosticStore.getEvents().lastOrNull {
                it.category == "LLAMA_LOAD" && it.message.startsWith("Loading ${file.name} (threads=2, n_ctx=")
            }?.message ?: error("Actual admission diagnostic missing")
            // Only extract a context integer from this fixture-owned event;
            // never print diagnostic history, paths or unrelated text.
            val prefix = "Loading ${file.name} (threads=2, n_ctx="
            val suffix = ", kv=${quant.label})"
            check(approvalMessage.startsWith(prefix) && approvalMessage.endsWith(suffix))
            val approved = approvalMessage.removePrefix(prefix).removeSuffix(suffix).toInt()
            val nativeCtx = runtime.nativeGetActiveCtx()
            val effective = checkNotNull(runtime.loadedEffectiveKvQuant)
            check(runtime.isLoadedFor(file) && runtime.nativeIsLoaded() &&
                runtime.nativeGetModelTrainCtx() > 0 && approved in 512..requested &&
                approved % 256 == 0 && nativeCtx in 1..approved &&
                runtime.getActiveContextSize() == nativeCtx && runtime.configuredContextSize == requested)
            check(runtime.loadedKvRequest == quant && effective in setOf(quant, KvCacheQuant.FP16))
            // If strict metadata is unavailable, a successful FP16 fallback
            // from this Q8 request is forbidden. If it is available, the
            // engine checks its own internal cap; don't invent its value.
            if (strict == null) check(effective == quant)
            evidence("NATIVE_LOAD_APPROVED_${approved}_ACTUAL_${nativeCtx}_REQUESTED_${quant.name}_INIT_${effective.name}")
            if (effective == quant) evidence("PRIMARY_INIT_ONLY")
            else evidence("NATURAL_FP16_INIT_STRICT_QUALIFIED")

            val generation = runtime.nativeGetLoadedModelGeneration(file.absolutePath)
            check(generation > 0L)
            var budgetCalls = 0
            val reused = runtime.reloadContextConfig(nativeCtx, quant) { _, _ ->
                budgetCalls++
                null to "Synthetic no-fit admission sentinel"
            }.getOrThrow()
            check(budgetCalls == 0 && reused.first == nativeCtx &&
                runtime.nativeGetLoadedModelGeneration(file.absolutePath) == generation &&
                runtime.loadedEffectiveKvQuant == effective && runtime.loadedKvRequest == quant &&
                runtime.isLoadedFor(file))
            evidence("IDENTICAL_WARM_REUSE_VERIFIED")
            runtime.releaseForBackendSwitch().getOrThrow()
            check(!runtime.isLoaded() && !runtime.nativeIsLoaded() && runtime.nativeGetActiveCtx() == 0 &&
                runtime.loadedKvRequest == null && runtime.loadedEffectiveKvQuant == null && offline())
            evidence("NATIVE_UNLOAD_VERIFIED")
        } finally {
            runtime.closeAfterOwnerDrain().getOrThrow()
        }
    }
}
