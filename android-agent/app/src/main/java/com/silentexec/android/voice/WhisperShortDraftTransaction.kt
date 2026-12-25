package com.silentexec.android.voice

import com.silentexec.android.nlp.ExclusiveVoicePreparation
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ShortVoiceFailure { ASSETS, RUNTIME, NATIVE, CLEANUP, INVALID_TEXT }
internal sealed interface ShortVoiceOutcome {
    data class Draft(val text: String) : ShortVoiceOutcome
    data object NoSpeech : ShortVoiceOutcome
    data class Failed(val reason: ShortVoiceFailure) : ShortVoiceOutcome
}

/** Test seam for the private JNI boundary. No real implementation outside WhisperSmallNative. */
internal interface ShortVoiceNativeCalls {
    fun isIdle(): Boolean
    fun vad(vadPath: String, pcm: ShortArray): Int
    fun decode(modelPath: String, language: String, pcm: ShortArray,
               cancellation: DictationCancellation, output: ByteArray): Int
}

/**
 * Explicit, bounded experimental short-utterance transaction, NOT full ASR.
 * The same worker must own the verified asset lease and the foreground-bound
 * exclusive runtime for every native call including VAD and idle confirmation.
 * Input is transferred by copy; the caller buffer is wiped even on rejection.
 * No microphone, storage of PCM, logging, automatic dispatch or network.
 */
internal class WhisperShortDraftTransaction private constructor(
    private val epoch: VoiceForegroundEpochGate.Epoch,
    private val transition: ExclusiveVoiceRuntimeTransition,
    input: ShortArray,
    private val language: LocalDictationLanguage,
    private val acquireAssets: () -> VoiceAssetLoadAdmission,
    private val native: ShortVoiceNativeCalls,
    private val deliveryAllowed: () -> Boolean
) {
    private val lock = Any()
    private val cancelled = AtomicBoolean(false)
    private var pcm: ShortArray? = input
    private var started = false
    private var complete = false
    private var outcome: ShortVoiceOutcome? = null

    private fun active(): Boolean = !cancelled.get() && epoch.isActive()

    /** Signal Stop; never release a running worker or wipe its live JNI input. */
    fun cancel() {
        cancelled.set(true)
        synchronized(lock) {
            if (!started) {
                pcm?.fill(0)
                pcm = null
                complete = true
            }
            outcome = null
        }
        epoch.detachCancellation(this)
        transition.cancel()
    }

    /** Call once on the dedicated worker; no native operation occurs on the UI thread. */
    fun runWorker(): Boolean {
        if (!active()) { cancel(); return false }
        val input = synchronized(lock) {
            if (started || complete || !active()) return false
            val samples = pcm ?: return false
            pcm = null
            started = true
            samples
        }
        var result: ShortVoiceOutcome? = null
        try {
            result = execute(input)
        } finally {
            input.fill(0)
            val retained = synchronized(lock) {
                complete = true
                outcome = result.takeIf { active() }
                outcome != null
            }
            if (!retained) epoch.detachCancellation(this)
        }
        return true
    }

    /**
     * One editable draft result, never auto-submission. The production caller
     * is additionally fenced by its VM's live epoch and main-thread check.
     */
    fun takeOutcome(current: VoiceForegroundEpochGate.Epoch): ShortVoiceOutcome? {
        if (current !== epoch || !deliveryAllowed()) return null
        val result = synchronized(lock) {
            if (!complete || !active()) return@synchronized null
            outcome.also { outcome = null }
        }
        if (result != null) epoch.detachCancellation(this)
        return result
    }

    private fun execute(input: ShortArray): ShortVoiceOutcome? {
        var assets: VerifiedVoiceAssetLease? = null
        var runtimeReady = false
        var nativeEntered = false
        var uncertainNative = false
        var cleanupConfirmed = false
        fun guard(): Boolean = active() && transition.canLoadOnCurrentWorker() &&
            assets?.isActiveOnCurrentWorker() == true
        fun cleanupOwned(): Boolean = transition.ownsCleanupOnCurrentWorker() && assets?.isActiveOnCurrentWorker() == true
        fun confirmIdle(): Boolean {
            if (!cleanupOwned()) { uncertainNative = true; return false }
            nativeEntered = true
            val idle = native.isIdle()
            if (!idle) uncertainNative = true
            return idle
        }

        val result = try {
            run phase@ {
                if (!active() || transition.isCancelled()) return@phase null
                when (val load = acquireAssets()) {
                    is VoiceAssetLoadAdmission.Ready -> assets = load.lease
                    else -> return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.ASSETS)
                }
                if (!active() || transition.isCancelled()) return@phase null
                when (transition.prepareOnWorker()) {
                    ExclusiveVoicePreparation.READY -> runtimeReady = true
                    ExclusiveVoicePreparation.CANCELLED -> return@phase null
                    else -> return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.RUNTIME)
                }
                if (!guard()) return@phase null
                val pair = checkNotNull(assets)
                val vadPath = pair.vadFile().absolutePath
                val modelPath = pair.modelFile().absolutePath
                if (!guard()) return@phase null
                if (!confirmIdle()) return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.CLEANUP)
                if (!guard()) return@phase null
                // The pinned VAD API has no abort callback. Cancellation is
                // observed after it returns; its worker leases remain held.
                val vad = native.vad(vadPath, input)
                if (!confirmIdle()) return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.CLEANUP)
                if (!guard()) return@phase null
                when (vad) {
                    0 -> return@phase ShortVoiceOutcome.NoSpeech
                    1 -> Unit
                    else -> return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.NATIVE)
                }
                val output = ByteArray(MAX_UTF8_BYTES)
                try {
                    val token = DictationCancellation(::guard)
                    if (!guard()) return@phase null
                    val code = native.decode(modelPath, if (language == LocalDictationLanguage.ARABIC) "ar" else "en",
                        input, token, output)
                    if (!confirmIdle()) return@phase ShortVoiceOutcome.Failed(ShortVoiceFailure.CLEANUP)
                    if (!guard() || code == -2 || code == -3) return@phase null
                    when {
                        code == 0 -> ShortVoiceOutcome.NoSpeech
                        code < 0 -> ShortVoiceOutcome.Failed(ShortVoiceFailure.NATIVE)
                        code > output.size -> ShortVoiceOutcome.Failed(ShortVoiceFailure.INVALID_TEXT)
                        else -> strictDraft(output, code)
                    }
                } finally {
                    output.fill(0)
                }
            }
        } catch (failure: Throwable) {
            if (nativeEntered) uncertainNative = true
            if (failure !is Exception && failure !is LinkageError) throw failure
            ShortVoiceOutcome.Failed(ShortVoiceFailure.NATIVE)
        } finally {
            // Always probe actual native state after any attempted JNI entry.
            // A previous failed/throwing probe is sticky; later idle cannot
            // establish ownership of an unknown operation retroactively.
            val idleAfter = !nativeEntered || (cleanupOwned() && runCatching { native.isIdle() }.getOrDefault(false))
            val nativeReleased = idleAfter && !uncertainNative
            val assetFinished = assets?.let { lease ->
                runCatching { lease.finish(nativeReleased) }.getOrDefault(false)
            } ?: true
            val runtimeFinished = runCatching {
                if (runtimeReady) transition.finishAfterVoiceCleanup(nativeReleased && assetFinished)
                else { transition.cancel(); true }
            }.getOrDefault(false)
            cleanupConfirmed = nativeReleased && assetFinished && runtimeFinished
        }
        return if (!cleanupConfirmed) ShortVoiceOutcome.Failed(ShortVoiceFailure.CLEANUP) else result
    }

    companion object {
        const val MIN_PCM_SAMPLES = 1600
        const val MAX_PCM_SAMPLES = 40960
        const val MAX_UTF8_BYTES = 16384
        private const val MAX_DRAFT_CHARS = 4096

        fun validInput(pcm: ShortArray): Boolean = pcm.size in MIN_PCM_SAMPLES..MAX_PCM_SAMPLES

        /** Claim the exact VM reservation once. A foreign claim cannot cancel another worker. */
        internal fun create(
            epoch: VoiceForegroundEpochGate.Epoch,
            transition: ExclusiveVoiceRuntimeTransition,
            explicitOptIn: Boolean,
            input: ShortArray,
            language: LocalDictationLanguage,
            acquireAssets: () -> VoiceAssetLoadAdmission,
            native: ShortVoiceNativeCalls,
            deliveryAllowed: () -> Boolean
        ): WhisperShortDraftTransaction? {
            if (!transition.claimShortVoiceTransaction(epoch)) {
                input.fill(0)
                return null
            }
            if (!explicitOptIn || !epoch.isActive() || !validInput(input)) {
                input.fill(0)
                transition.cancel()
                return null
            }
            val copy = try {
                input.copyOf()
            } catch (failure: Throwable) {
                transition.cancel()
                throw failure
            } finally {
                input.fill(0)
            }
            try {
                val transaction = WhisperShortDraftTransaction(epoch, transition, copy, language, acquireAssets, native, deliveryAllowed)
                if (!epoch.bindCancellation(transaction, transaction::cancel) || !epoch.isActive() || transition.isCancelled()) {
                    transaction.cancel()
                    return null
                }
                return transaction
            } catch (failure: Throwable) {
                copy.fill(0)
                transition.cancel()
                throw failure
            }
        }

        private fun strictDraft(bytes: ByteArray, count: Int): ShortVoiceOutcome {
            val chars = CharArray(MAX_DRAFT_CHARS)
            try {
                val decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val target = CharBuffer.wrap(chars)
                val source = ByteBuffer.wrap(bytes, 0, count)
                val decoded = decoder.decode(source, target, true)
                if (decoded.isError || decoded.isOverflow || source.hasRemaining())
                    return ShortVoiceOutcome.Failed(ShortVoiceFailure.INVALID_TEXT)
                val flushed = decoder.flush(target)
                if (flushed.isError || flushed.isOverflow)
                    return ShortVoiceOutcome.Failed(ShortVoiceFailure.INVALID_TEXT)
                if ((0 until target.position()).any { chars[it] == '\u0000' })
                    return ShortVoiceOutcome.Failed(ShortVoiceFailure.INVALID_TEXT)
                val text = String(chars, 0, target.position()).trim()
                return if (text.isEmpty()) ShortVoiceOutcome.NoSpeech else ShortVoiceOutcome.Draft(text)
            } finally {
                chars.fill('\u0000')
            }
        }
    }
}
