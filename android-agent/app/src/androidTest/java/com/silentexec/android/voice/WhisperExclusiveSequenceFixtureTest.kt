package com.silentexec.android.voice

import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.ExclusiveVoicePreparation
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exact ABI of the existing tested hidden-symbol JNI bridge. Test source only. */
internal object WhisperSmallBridgeProbe {
    @JvmStatic external fun nativeIsIdle(): Boolean
    @JvmStatic external fun nativeVAD(vad: String, pcm: ShortArray): Int
    @JvmStatic external fun nativeDecode(
        model: String, language: String, pcm: ShortArray,
        cancellation: DictationCancellation, signal: WhisperEncoderSignal?, output: ByteArray
    ): Int
}

/** Existing ABI type; not used by this non-cancellation sequence. */
class WhisperEncoderSignal {
    val entered = CountDownLatch(1)
    val continueEncoder = CountDownLatch(1)
    fun onEncoderStarted(): Boolean {
        entered.countDown()
        return continueEncoder.await(5, TimeUnit.SECONDS)
    }
}

/**
 * Disposable, offline x86 emulator. Actual resident GGUF → exclusive owner
 * release → real reduced-context Whisper → native cleanup → actual GGUF reload.
 * Copied voice coordinators live only in androidTest for this sequence; no
 * product installation, model selector, speech route or user recording.
 */
class WhisperExclusiveSequenceFixtureTest {
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
            } finally { buffer.fill(0) }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun readPcm(file: File): ShortArray {
        check(file.length() == 337964L)
        val raw = file.readBytes()
        try {
            fun ascii(start: Int, size: Int) = String(raw, start, size, Charsets.US_ASCII)
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            check(ascii(0,4) == "RIFF" && ascii(8,4) == "WAVE" && ascii(12,4) == "fmt ")
            check(b.getInt(16) == 16 && b.getShort(20).toInt() == 1 && b.getShort(22).toInt() == 1)
            check(b.getInt(24) == 16000 && b.getInt(28) == 32000 && b.getShort(32).toInt() == 2 && b.getShort(34).toInt() == 16)
            check(ascii(36,4) == "data" && b.getInt(40) == raw.size - 44)
            b.position(44)
            // Exact previously used public EN clip prefix, not a user mic.
            return ShortArray(40960) { b.short }
        } finally { raw.fill(0) }
    }

    private fun fixtureCapture(pcm: ShortArray) = BoundedPcm16Capture({
        var offset = 0
        object : Pcm16Source {
            override fun start() = Unit
            override fun read(destination: ShortArray, count: Int): Int {
                val n = minOf(count, pcm.size - offset)
                pcm.copyInto(destination, 0, offset, offset + n)
                offset += n
                return n
            }
            override fun close() = Unit
        }
    }, SystemClock::elapsedRealtime, maxSamples = pcm.size)

    @Test fun actualGgufWhisperGgufSequenceUnderExclusiveOwner() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("whisperExclusiveSequenceFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        check(SilentExecAccessibilityService.get() == null)
        val gguf = File(context.filesDir, "ci-voice-sequential.gguf")
        val wav = File(context.filesDir, "whisper-jni-fixture/en_us-1904.wav")
        check(gguf.isFile && sha(gguf) == "bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169")
        check(wav.isFile && sha(wav) == "2534b7925ac5791bdac1687c3ccdde99ca390773db3f4eb8023119fd5d94e4a9")
        check(WhisperVoiceArtifactAdmission.inspect(context) == VoiceArtifactStatus.NotOptedIn)
        val settings = AppSettings(context)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.activeModelFile = ""
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply {
            putString("whisper_exclusive_sequence", stage)
        })
        fun awaitState(timeoutMs: Long, label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                if (predicate()) return
                SystemClock.sleep(20)
            }
            throw AssertionError(label)
        }
        fun ggufLoaded() {
            check(vm.llamaEngine.isLoaded() && vm.llamaEngine.nativeIsLoaded() &&
                vm.llamaEngine.nativeGetActiveCtx() > 0 && vm.llamaEngine.nativeGetModelTrainCtx() > 0)
        }
        fun ggufReleased() {
            check(vm.llamaEngine.hasConfirmedExclusiveRelease() &&
                !vm.llamaEngine.nativeIsLoaded() && vm.llamaEngine.nativeGetActiveCtx() == 0 &&
                vm.llamaEngine.nativeGetModelTrainCtx() == 0)
            // No loaded LiteRT model in this fixture, only idle close contract.
            check(vm.liteRtLmRuntime.hasConfirmedExclusiveRelease())
        }
        fun ordinaryBlocked() {
            check(vm.agentModelWork.blocksDiagnostic(false) &&
                vm.agentModelWork.blocksRuntimeMutation(false, false, vm.chatModelWork))
            val agent = CompletableDeferred<Unit>()
            val chat = CompletableDeferred<Unit>()
            try {
                check(!vm.agentModelWork.track(agent))
                check(!vm.chatModelWork.track(chat))
            } finally {
                agent.cancel()
                chat.cancel()
            }
        }
        fun loadGgufUnderOwner() {
            val lease = CompletableDeferred<Unit>()
            try {
                inst.runOnMainSync {
                    check(vm.hasRuntimeAdmission() && vm.agentModelWork.track(lease))
                    check(vm.reserveExclusiveVoiceRuntime(explicitOptIn = true) == null)
                }
                check(vm.llamaEngine.loadModel(gguf, threads = 2, nCtx = 2048))
                ggufLoaded()
            } finally { lease.complete(Unit) }
            check(!vm.agentModelWork.hasOutstandingWork())
        }
        val worker = Executors.newSingleThreadExecutor()
        var transition: ExclusiveVoiceRuntimeTransition? = null
        try {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            awaitState(20_000, "App owner not admitted and idle") {
                var accepted = false
                inst.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    if (candidate != null && !candidate.isDestroyed && !candidate.isFinishing &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate)
                    ) {
                        activity = candidate
                        val owner = ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java]
                        if (owner.hasRuntimeAdmission() && !owner.agentModelWork.hasOutstandingWork() &&
                            !owner.chatModelWork.hasOutstandingWork() && !owner.uiState.isRunning &&
                            !owner.chatState.isStreaming && !owner.chatState.isModelLoading) {
                            vm = owner
                            accepted = true
                        }
                    }
                }
                accepted
            }
            check(!vm.llamaEngine.nativeIsLoaded() && !vm.liteRtLmRuntime.isLoaded())
            loadGgufUnderOwner()
            evidence("actual_resident_gguf_loaded_then_ordinary_worker_returned")
            inst.runOnMainSync {
                check(vm.reserveExclusiveVoiceRuntime(explicitOptIn = false) == null)
                transition = checkNotNull(vm.reserveExclusiveVoiceRuntime(explicitOptIn = true))
                ordinaryBlocked()
            }
            val admitted = checkNotNull(transition)
            ggufLoaded()
            evidence("exclusive_reserved_blocks_ordinary_before_unload")

            val future = worker.submit(Callable {
                check(admitted.prepareOnWorker() == ExclusiveVoicePreparation.READY)
                var cleanupConfirmed = false
                try {
                    check(admitted.canLoadOnCurrentWorker() && network.activeNetwork == null)
                    ggufReleased()
                    ordinaryBlocked()
                    evidence("actual_gguf_released_litert_idle_contract_before_whisper")

                    // Exact read-only product-candidate preflight (copied into
                    // androidTest). Asset bytes were staged by CI in filesDir;
                    // no install or network fetching happens inside the app.
                    val status = WhisperVoiceArtifactAdmission.inspect(context, explicitOptIn = true)
                    check(status == VoiceArtifactStatus.VerifiedOnDisk) {
                        "Pinned voice artifact preflight did not verify: " + status.javaClass.simpleName
                    }
                    val folder = File(context.filesDir, VoiceArtifactAdmission.DIRECTORY)
                    val model = File(folder, WhisperVoiceArtifacts.model.filename)
                    val vad = File(folder, WhisperVoiceArtifacts.vad.filename)
                    check(admitted.canLoadOnCurrentWorker())
                    System.loadLibrary("silentexec_whisper_small_bridge")
                    check(WhisperSmallBridgeProbe.nativeIsIdle())
                    ggufReleased()
                    evidence("actual_voice_assets_verified_and_hidden_jni_idle")

                    val speech = readPcm(wav)
                    val observedPcm = AtomicReference<ShortArray?>()
                    val decoderHeld = AtomicBoolean(false)
                    val decodes = AtomicInteger()
                    try {
                        val bridge = LocalPcmDraftBridge(
                            presence = { pcm, cancellation ->
                                check(admitted.canLoadOnCurrentWorker() && !cancellation.isCancelled())
                                ggufReleased()
                                observedPcm.set(pcm)
                                check(WhisperSmallBridgeProbe.nativeIsIdle())
                                val vadResult = WhisperSmallBridgeProbe.nativeVAD(vad.path, pcm)
                                check(WhisperSmallBridgeProbe.nativeIsIdle())
                                when (vadResult) {
                                    0 -> SpeechPresence.NO_SPEECH
                                    1 -> SpeechPresence.SPEECH
                                    else -> error("Native VAD failed")
                                }
                            },
                            reserveDecoder = {
                                // This is a check within the same actual process
                                // exclusive token, not a second unrelated permit.
                                check(admitted.canLoadOnCurrentWorker())
                                ggufReleased()
                                ordinaryBlocked()
                                check(WhisperSmallBridgeProbe.nativeIsIdle())
                                check(decoderHeld.compareAndSet(false, true))
                                AutoCloseable {
                                    check(WhisperSmallBridgeProbe.nativeIsIdle())
                                    ggufReleased()
                                    check(decoderHeld.compareAndSet(true, false))
                                }
                            },
                            decoder = LocalPcmDecoder { pcm, language, cancellation ->
                                check(decoderHeld.get() && admitted.canLoadOnCurrentWorker())
                                check(language == LocalDictationLanguage.ENGLISH)
                                val bytes = ByteArray(16384)
                                try {
                                    decodes.incrementAndGet()
                                    val n = WhisperSmallBridgeProbe.nativeDecode(
                                        model.path, "en", pcm, cancellation, null, bytes
                                    )
                                    when {
                                        n == 0 -> LocalDecodeOutcome.NoSpeech
                                        n in 1..bytes.size -> {
                                            val text = Charsets.UTF_8.newDecoder()
                                                .onMalformedInput(CodingErrorAction.REPORT)
                                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                                .decode(ByteBuffer.wrap(bytes, 0, n)).toString()
                                            check(text.length <= 4096)
                                            LocalDecodeOutcome.Text(text)
                                        }
                                        else -> error("Native reduced-context decode failed")
                                    }
                                } finally { bytes.fill(0) }
                            }
                        )
                        val owner = bridge.activateOwner()
                        val ticket = (bridge.begin(owner, fixtureCapture(speech), LocalDictationLanguage.ENGLISH)
                            as LocalPcmDraftBridge.Admission.Accepted).ticket
                        check(bridge.runWorker(ticket))
                        val draft = bridge.takeOutcome(owner, ticket)
                        check(draft is LocalDictationOutcome.Draft && draft.text.isNotBlank() &&
                            draft.text.length <= 4096) { "Actual decode did not produce a bounded draft" }
                        check(bridge.takeOutcome(owner, ticket) == null && decodes.get() == 1)
                        bridge.retireOwner(owner)
                        check(checkNotNull(observedPcm.get()).all { it == 0.toShort() })
                        check(!decoderHeld.get() && WhisperSmallBridgeProbe.nativeIsIdle())
                        ggufReleased()
                        ordinaryBlocked()
                        check(admitted.canLoadOnCurrentWorker() && network.activeNetwork == null)
                    } finally { speech.fill(0) }
                    check(speech.all { it == 0.toShort() })
                    cleanupConfirmed = true
                    // Never print or persist the actual recognized text.
                    evidence("actual_whisper_bounded_draft_pcm_wiped_native_cleanup_gguf_still_released")
                } finally {
                    // If anything unverified happens, quarantine rather than
                    // admit another model. Same native-owning worker only.
                    check(admitted.finishAfterVoiceCleanup(confirmedReleased = cleanupConfirmed))
                }
                cleanupConfirmed
            })
            check(future.get(120, TimeUnit.SECONDS))
            check(!vm.agentModelWork.blocksDiagnostic(false) && WhisperSmallBridgeProbe.nativeIsIdle())
            evidence("same_worker_confirmed_whisper_cleanup_released_exclusive_token")

            loadGgufUnderOwner()
            check(WhisperSmallBridgeProbe.nativeIsIdle())
            evidence("same_owner_actual_gguf_reloaded_whisper_idle")
            val cleanup = CompletableDeferred<Unit>()
            try {
                inst.runOnMainSync { check(vm.agentModelWork.track(cleanup)) }
                vm.llamaEngine.releaseForBackendSwitch().getOrThrow()
                check(vm.llamaEngine.hasConfirmedExclusiveRelease())
            } finally { cleanup.complete(Unit) }
            check(WhisperSmallBridgeProbe.nativeIsIdle() && network.activeNetwork == null &&
                SilentExecAccessibilityService.get() == null)
            evidence("both_native_runtimes_idle_offline_no_mic")
        } finally {
            transition?.cancel()
            worker.shutdownNow()
            inst.runOnMainSync { activity?.finish() }
        }
    }
}
