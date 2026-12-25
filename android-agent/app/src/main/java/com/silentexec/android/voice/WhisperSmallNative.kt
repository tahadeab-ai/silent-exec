package com.silentexec.android.voice

import android.content.Context
import com.silentexec.android.BuildConfig
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition

/**
 * Packaged experimental JNI boundary only. No production speech route calls
 * this object. The native decoder is still deliberately limited to 2.56 s of
 * PCM, audio_ctx 128 and 16 tokens; not a full ASR engine or default model.
 *
 * A future adapter must obtain an actual process-exclusive native owner,
 * confirm resident LLM release and pin/verify both private voice artifacts
 * under install/load ownership, then keep that lease through native cleanup.
 * The only internal short-draft entry is now a guarded transaction factory.
 * No current UI calls it; real JNI use through it still needs isolated proof.
 */
internal object WhisperSmallNative {
    const val MAX_EXPERIMENTAL_PCM_SAMPLES = WhisperShortDraftTransaction.MAX_PCM_SAMPLES
    const val MAX_UTF8_BYTES = WhisperShortDraftTransaction.MAX_UTF8_BYTES

    @Volatile private var loaded = false

    /** Debug-only package/linker probe, not model admission. No eager load. */
    @Synchronized
    fun debugProbeIdle(explicitOptIn: Boolean): Boolean {
        if (!BuildConfig.DEBUG || !explicitOptIn) return false
        return runCatching {
            ensureLoaded()
            nativeIsIdle()
        }.getOrDefault(false)
    }

    fun debugLibraryLoaded(): Boolean = BuildConfig.DEBUG && loaded

    @Synchronized
    private fun ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("silentexec_whisper_small_native")
            loaded = true
        }
    }

    /** Private JNI calls only through the exact worker-owned short transaction. */
    internal fun createShortDraftTransaction(
        context: Context,
        foreground: VoiceForegroundEpochGate.Epoch,
        transition: ExclusiveVoiceRuntimeTransition,
        explicitOptIn: Boolean,
        language: LocalDictationLanguage,
        pcm: ShortArray,
        deliveryAllowed: () -> Boolean
    ): WhisperShortDraftTransaction? {
        val application = context.applicationContext
        return WhisperShortDraftTransaction.create(
            foreground, transition, explicitOptIn, pcm, language,
            acquireAssets = { WhisperVoiceAssetStore.acquireVerifiedLoad(application, explicitOptIn) },
            native = object : ShortVoiceNativeCalls {
                override fun isIdle(): Boolean {
                    ensureLoaded()
                    return nativeIsIdle()
                }
                override fun vad(vadPath: String, pcm: ShortArray): Int = nativeVAD(vadPath, pcm)
                override fun decode(modelPath: String, language: String, pcm: ShortArray,
                                    cancellation: DictationCancellation, output: ByteArray): Int =
                    nativeDecode(modelPath, language, pcm, cancellation, output)
            },
            deliveryAllowed = deliveryAllowed
        )
    }

    // Raw JNI remains private. No current Chat, Agent, Android ASR or settings route calls it.
    @JvmStatic private external fun nativeIsIdle(): Boolean
    @JvmStatic private external fun nativeVAD(vad: String, pcm: ShortArray): Int
    @JvmStatic private external fun nativeDecode(
        model: String, language: String, pcm: ShortArray,
        cancellation: DictationCancellation, output: ByteArray
    ): Int
}
