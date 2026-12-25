package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import org.junit.Test

/** Actual packaged library probe: no model assets, microphone, or decode. */
class WhisperNativePackagingFixtureTest {
    @Test fun packagedWhisperLibraryLoadsOnlyAfterExplicitDebugOptIn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("whisperNativePackagingFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.SUPPORTED_ABIS.contains("x86_64"))
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null)
        check(OnDeviceLlamaEngine.isNativeLoaded)
        val llama = OnDeviceLlamaEngine(context)
        fun llamaIdle() {
            check(!llama.nativeIsLoaded() && llama.nativeGetActiveCtx() == 0 &&
                llama.nativeGetModelTrainCtx() == 0)
        }
        fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply {
            putString("whisper_native_packaging", marker)
        })
        llamaIdle()
        check(!WhisperSmallNative.debugLibraryLoaded())
        check(!WhisperSmallNative.debugProbeIdle(explicitOptIn = false))
        check(!WhisperSmallNative.debugLibraryLoaded())
        evidence("debug_opt_in_false_no_whisper_load")

        check(WhisperSmallNative.debugProbeIdle(explicitOptIn = true))
        check(WhisperSmallNative.debugLibraryLoaded())
        llamaIdle()
        check(network.activeNetwork == null)
        evidence("packaged_hidden_whisper_and_llama_libraries_idle")

        check(WhisperSmallNative.debugProbeIdle(explicitOptIn = true))
        check(!WhisperSmallNative.debugProbeIdle(explicitOptIn = false))
        llamaIdle()
        evidence("repeated_idle_probe_no_model_no_mic_no_network")
    }
}
