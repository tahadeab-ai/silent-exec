package com.silentexec.android.voice

import com.silentexec.android.BuildConfig

/**
 * Packaged experimental JNI boundary only. No production speech route calls
 * this object. The native decoder is still deliberately limited to 2.56 s of
 * PCM, audio_ctx 128 and 16 tokens; not a full ASR engine or default model.
 *
 * A future adapter must obtain an actual process-exclusive native owner,
 * confirm resident LLM release and pin/verify both private voice artifacts
 * under install/load ownership, then keep that lease through native cleanup.
 * Do not expose a decoder entry point until that integration is reviewed.
 */
internal object WhisperSmallNative {
    const val MAX_EXPERIMENTAL_PCM_SAMPLES = 40960
    const val MAX_UTF8_BYTES = 16384

    @Volatile private var loaded = false

    /** Debug-only package/linker probe, not model admission. No eager load. */
    @Synchronized
    fun debugProbeIdle(explicitOptIn: Boolean): Boolean {
        if (!BuildConfig.DEBUG || !explicitOptIn) return false
        return runCatching {
            if (!loaded) {
                System.loadLibrary("silentexec_whisper_small_native")
                loaded = true
            }
            nativeIsIdle()
        }.getOrDefault(false)
    }

    fun debugLibraryLoaded(): Boolean = BuildConfig.DEBUG && loaded

    // JNI is private until the exclusive runtime/asset/foreground adapter
    // exists. Preserve exact names in R8; no model can be loaded by the
    // current product's Chat, Agent, Android ASR or settings paths.
    @JvmStatic private external fun nativeIsIdle(): Boolean
    @JvmStatic private external fun nativeVAD(vad: String, pcm: ShortArray): Int
    @JvmStatic private external fun nativeDecode(
        model: String, language: String, pcm: ShortArray,
        cancellation: DictationCancellation, output: ByteArray
    ): Int
}
