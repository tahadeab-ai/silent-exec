package com.silentexec.android.voice

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Candidate local microphone boundary. Single use, with all source operations
 * on the caller's worker (not the UI thread). No file, network, decoder or
 * speech callback is reachable here. UI/token admission remains a separate gate.
 */
internal interface Pcm16Source : AutoCloseable {
    fun start()
    /** Nonblocking: zero means not yet available; negative means failure. */
    fun read(destination: ShortArray, count: Int): Int
    override fun close()
}

internal enum class PcmCaptureEnd { STOPPED, BUFFER_LIMIT, TIME_LIMIT }
internal enum class PcmCaptureFailure { SOURCE, READ, CLEANUP }
internal sealed interface PcmCaptureOutcome {
    /** The caller exclusively owns this bounded buffer and must wipe it after use. */
    class Completed(val samples: ShortArray, val end: PcmCaptureEnd) : PcmCaptureOutcome {
        fun wipe() = samples.fill(0)
    }
    data object Empty : PcmCaptureOutcome
    data object Cancelled : PcmCaptureOutcome
    data class Failed(val cause: PcmCaptureFailure) : PcmCaptureOutcome
}

/**
 * A worker owns source creation, start, read and close. Requests are atomic and
 * never release a recorder concurrently with its read. Nonblocking read plus
 * bounded idle wait avoid a busy loop and let cancellation take precedence.
 */
internal class BoundedPcm16Capture(
    private val newSource: () -> Pcm16Source,
    private val elapsedMillis: () -> Long,
    private val idleWait: () -> Unit = { Thread.sleep(10) },
    private val maxSamples: Int = MAX_SAMPLES,
    private val maxMillis: Long = MAX_MILLIS
) {
    companion object {
        const val SAMPLE_RATE = 16000
        const val MAX_MILLIS = 10_000L
        const val MAX_SAMPLES = 160_000
        private const val READ_SAMPLES = 320
    }

    init {
        require(maxSamples in 1..MAX_SAMPLES)
        require(maxMillis in 1..MAX_MILLIS)
    }

    private enum class State { RUNNING, STOP_REQUESTED, CANCELLED, FINISHED }
    private val state = AtomicReference(State.RUNNING)
    private val invoked = AtomicBoolean(false)

    fun requestStop() {
        state.compareAndSet(State.RUNNING, State.STOP_REQUESTED)
    }

    fun cancel() {
        while (true) {
            val current = state.get()
            if (current == State.FINISHED || current == State.CANCELLED) return
            if (state.compareAndSet(current, State.CANCELLED)) return
        }
    }

    fun capture(): PcmCaptureOutcome {
        check(invoked.compareAndSet(false, true)) { "Capture is single-use" }
        if (state.get() != State.RUNNING) {
            return complete(PcmCaptureOutcome.Empty)
        }

        val accumulated = ShortArray(maxSamples)
        val scratch = ShortArray(minOf(maxSamples, READ_SAMPLES))
        try {
            var source: Pcm16Source? = null
            var count = 0
            var failure: PcmCaptureFailure? = null
            var end = PcmCaptureEnd.STOPPED
            val startedAt = elapsedMillis()
            try {
                source = newSource()
                if (state.get() == State.RUNNING) source.start()
                while (state.get() == State.RUNNING) {
                    if (elapsedMillis() - startedAt >= maxMillis) {
                        end = PcmCaptureEnd.TIME_LIMIT
                        break
                    }
                    val requested = minOf(scratch.size, maxSamples - count)
                    if (requested == 0) {
                        end = PcmCaptureEnd.BUFFER_LIMIT
                        break
                    }
                    val actual = try {
                        source.read(scratch, requested)
                    } catch (_: RuntimeException) {
                        failure = PcmCaptureFailure.READ
                        break
                    }
                    if (actual !in 0..requested) {
                        failure = PcmCaptureFailure.READ
                        break
                    }
                    // Cancellation may arrive while an in-flight nonblocking read
                    // returns. It never publishes that data, even on final read.
                    if (state.get() == State.CANCELLED) break
                    if (actual == 0) {
                        idleWait()
                        continue
                    }
                    scratch.copyInto(accumulated, count, 0, actual)
                    count += actual
                }
            } catch (_: InterruptedException) {
                cancel()
                Thread.currentThread().interrupt()
            } catch (_: RuntimeException) {
                failure = PcmCaptureFailure.SOURCE
            } finally {
                try {
                    source?.close()
                } catch (_: RuntimeException) {
                    failure = PcmCaptureFailure.CLEANUP
                }
            }

            val outcome = when {
                failure != null -> PcmCaptureOutcome.Failed(failure!!)
                count == 0 -> PcmCaptureOutcome.Empty
                else -> PcmCaptureOutcome.Completed(accumulated.copyOf(count), end)
            }
            return complete(outcome)
        } finally {
            scratch.fill(0)
            accumulated.fill(0)
        }
    }

    /** Linearization point after source cleanup; cancel wins until this point. */
    private fun complete(outcome: PcmCaptureOutcome): PcmCaptureOutcome {
        while (true) {
            val current = state.get()
            if (current == State.CANCELLED) {
                (outcome as? PcmCaptureOutcome.Completed)?.wipe()
                check(state.compareAndSet(State.CANCELLED, State.FINISHED))
                return PcmCaptureOutcome.Cancelled
            }
            if (state.compareAndSet(current, State.FINISHED)) return outcome
        }
    }
}
