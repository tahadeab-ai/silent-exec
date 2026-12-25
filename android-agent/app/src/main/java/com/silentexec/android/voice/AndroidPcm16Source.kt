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
internal class AndroidPcm16Source private constructor(private val recorder: AudioRecord) : Pcm16Source {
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
            recorder.release()
        }
    }

    companion object {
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
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum, MIN_FRAME_BUFFER_BYTES))
                .build()
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED)
                check(recorder.sampleRate == RATE && recorder.channelCount == 1 &&
                    recorder.audioFormat == AudioFormat.ENCODING_PCM_16BIT)
                return AndroidPcm16Source(recorder)
            } catch (failure: RuntimeException) {
                recorder.release()
                throw failure
            }
        }
    }
}
