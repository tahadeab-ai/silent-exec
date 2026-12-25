package com.silentexec.android.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * Local 16 kHz mono PCM16 adapter; only called by the owning capture worker.
 * It does not request permission, redirect to network, persist or decode audio.
 */
internal class AndroidPcm16Source private constructor(
    private val recorder: AudioRecord,
    private val ownership: PcmRecorderGate.Lease
) : Pcm16Source {
    private var closed = false

    override fun start() {
        check(!closed)
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun read(destination: ShortArray, count: Int): Int {
        check(!closed)
        require(count in 1..destination.size)
        return recorder.read(destination, 0, count, AudioRecord.READ_NON_BLOCKING)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
        } finally {
            var released = false
            try {
                recorder.release()
                released = true
            } finally {
                ownership.finish(releaseConfirmed = released)
            }
        }
    }

    companion object {
        // Independent of Activity/VM/capture instances and kept until process exit.
        private val recorderGate = PcmRecorderGate()
        private const val RATE = BoundedPcm16Capture.SAMPLE_RATE
        private const val MAX_FRAME_BUFFER_BYTES = RATE * 2 // one second
        private const val MIN_FRAME_BUFFER_BYTES = 320 * 2 * 4

        fun open(context: Context): AndroidPcm16Source {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) { "Microphone permission required" }
            val minimum = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minimum in 1..MAX_FRAME_BUFFER_BYTES) { "Local PCM16 format unavailable" }
            val format = AudioFormat.Builder()
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val ownership = recorderGate.acquire()
            var recorder: AudioRecord? = null
            try {
                // Retain ownership while the platform constructor runs, even
                // if the Activity is cancelled or replaced in the meantime.
                val created = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(minimum, MIN_FRAME_BUFFER_BYTES))
                    .build()
                recorder = created
                check(created.state == AudioRecord.STATE_INITIALIZED)
                check(created.sampleRate == RATE && created.channelCount == 1 &&
                    created.audioFormat == AudioFormat.ENCODING_PCM_16BIT)
                return AndroidPcm16Source(created, ownership)
            } catch (failure: Throwable) {
                // If construction failed without a returned handle, the
                // platform cleanup cannot be independently verified. Fail
                // closed until process restart rather than allow overlap.
                var released = false
                try {
                    recorder?.let {
                        it.release()
                        released = true
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                } finally {
                    ownership.finish(releaseConfirmed = released)
                }
                throw failure
            }
        }
    }
}
