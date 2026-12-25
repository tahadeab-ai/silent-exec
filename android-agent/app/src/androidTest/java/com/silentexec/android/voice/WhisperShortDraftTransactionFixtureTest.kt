package com.silentexec.android.voice

import android.app.Activity
import android.app.Application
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
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disposable offline API 34/x86 fixture, actual packaged private JNI and VM
 * transaction. CI preseeds the exact already-pinned private files; this is
 * load verification, not a real-model installer test or full ASR benchmark.
 */
class WhisperShortDraftTransactionFixtureTest {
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

    private fun publicShortFixture(file: File): ShortArray {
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
            // Deliberately select the exact previously qualified 2.56-second
            // public EN prefix BEFORE admission. No user capture or truncation
            // of an oversized transaction input; that input is refused below.
            return ShortArray(40960) { b.short }
        } finally { raw.fill(0) }
    }

    @Test fun actualPackagedTransactionReleasesGgufAndReturnsOneBoundedDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("whisperShortDraftTransactionFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        check(SilentExecAccessibilityService.get() == null && !WhisperSmallNative.debugLibraryLoaded())
        val gguf = File(context.filesDir, "ci-voice-sequential.gguf")
        val wav = File(context.filesDir, "whisper-jni-fixture/en_us-1904.wav")
        check(gguf.isFile && sha(gguf) == "bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169")
        check(wav.isFile && sha(wav) == "2534b7925ac5791bdac1687c3ccdde99ca390773db3f4eb8023119fd5d94e4a9")
        val settings = AppSettings(context)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.activeModelFile = ""
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        lateinit var epoch: VoiceForegroundEpochGate.Epoch
        lateinit var composerBefore: String
        var transaction: WhisperShortDraftTransaction? = null
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply {
            putString("whisper_short_transaction", stage)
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
        fun ggufReleased(): Boolean = vm.llamaEngine.hasConfirmedExclusiveRelease() &&
            !vm.llamaEngine.nativeIsLoaded() && vm.llamaEngine.nativeGetActiveCtx() == 0 &&
            vm.llamaEngine.nativeGetModelTrainCtx() == 0 && vm.liteRtLmRuntime.hasConfirmedExclusiveRelease()
        fun ordinaryBlocked() {
            check(vm.agentModelWork.blocksDiagnostic(false) &&
                vm.agentModelWork.blocksRuntimeMutation(false, false, vm.chatModelWork))
            val agent = CompletableDeferred<Unit>()
            val chat = CompletableDeferred<Unit>()
            try {
                check(!vm.agentModelWork.track(agent)); check(!vm.chatModelWork.track(chat))
            } finally { agent.cancel(); chat.cancel() }
        }
        fun loadGgufUnderOwner(preReserved: CompletableDeferred<Unit>? = null) {
            val lease = preReserved ?: CompletableDeferred<Unit>()
            try {
                if (preReserved == null) inst.runOnMainSync {
                    check(vm.hasRuntimeAdmission()) { "Reload: session runtime admission lost" }
                    check(vm.ownsVoiceForegroundEpoch(epoch)) { "Reload: original foreground epoch revoked" }
                    check(vm.agentModelWork.track(lease)) { "Reload: ordinary worker reservation refused" }
                    check(vm.reserveExclusiveVoiceRuntime(epoch, explicitOptIn = true) == null) {
                        "Reload: voice reservation must refuse tracked ordinary worker"
                    }
                }
                check(vm.llamaEngine.loadModel(gguf, threads = 2, nCtx = 2048))
                ggufLoaded()
            } finally { lease.complete(Unit) }
            check(!vm.agentModelWork.hasOutstandingWork())
        }
        val worker = Executors.newSingleThreadExecutor()
        val initialLease = CompletableDeferred<Unit>()
        val application = context.applicationContext as Application
        val resumes = AtomicInteger()
        val pauses = AtomicInteger()
        val destroys = AtomicInteger()
        val observer = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityResumed(a: Activity) { if (a is MainActivity) resumes.incrementAndGet() }
            override fun onActivityPaused(a: Activity) { if (a is MainActivity) pauses.incrementAndGet() }
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) { if (a is MainActivity) destroys.incrementAndGet() }
        }
        fun lifecycleEvidence(phase: String, tokenChanged: Boolean? = null) {
            inst.sendStatus(2, Bundle().apply {
                putString("whisper_short_lifecycle", "$phase resumes=${resumes.get()} pauses=${pauses.get()} " +
                    "destroys=${destroys.get()} tokenChanged=${tokenChanged ?: "unknown"}")
            })
        }
        application.registerActivityLifecycleCallbacks(observer)
        try {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            awaitState(20_000, "App owner not admitted and idle") {
                var accepted = false
                inst.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    if (candidate != null && !candidate.isDestroyed && !candidate.isFinishing &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate)) {
                        val current = candidate.currentVoiceForegroundEpoch()
                        val owner = ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java]
                        if (current != null && owner.hasRuntimeAdmission() && !owner.agentModelWork.hasOutstandingWork() &&
                            !owner.chatModelWork.hasOutstandingWork() && !owner.uiState.isRunning &&
                            !owner.chatState.isStreaming && !owner.chatState.isModelLoading) {
                            // Read the real resumed epoch and reserve the first
                            // ordinary worker in one main-thread linearization.
                            // A separate dispatch could observe a revoked epoch.
                            check(owner.ownsVoiceForegroundEpoch(current)) { "Initial: foreground token not owned" }
                            check(owner.agentModelWork.track(initialLease)) { "Initial: ordinary worker reservation refused" }
                            check(owner.reserveExclusiveVoiceRuntime(current, explicitOptIn = true) == null) {
                                "Initial: voice reservation must refuse tracked ordinary worker"
                            }
                            activity = candidate
                            vm = owner
                            epoch = current
                            composerBefore = owner.chatState.composerText
                            accepted = true
                        }
                    }
                }
                accepted
            }
            check(!vm.llamaEngine.nativeIsLoaded() && !vm.liteRtLmRuntime.isLoaded())
            loadGgufUnderOwner(initialLease)
            // Ordinary GGUF loading is not a voice action. Its worker may
            // finish across a real pause/resume. No voice transaction exists.
            check(vm.hasRuntimeAdmission()) { "After initial GGUF load: retained runtime owner lost" }
            ggufLoaded()
            val initialEpoch = epoch
            lifecycleEvidence("after_ordinary_load", !initialEpoch.isActive())
            val tooLong = ShortArray(40961) { 7 }
            val notOptedIn = ShortArray(1600) { 7 }
            val speech = publicShortFixture(wav)
            try {
                awaitState(20_000, "No actual resumed same-VM foreground epoch before voice transaction") {
                    var accepted = false
                    inst.runOnMainSync {
                        val candidate = MainActivity.activeInstance
                        val current = candidate?.currentVoiceForegroundEpoch()
                        if (candidate != null && current != null && !candidate.isDestroyed && !candidate.isFinishing &&
                            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate) &&
                            ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java] === vm &&
                            vm.hasRuntimeAdmission() && vm.ownsVoiceForegroundEpoch(current)) {
                            // One main callback: current Activity token, same
                            // retained VM, actually resident GGUF and voice
                            // claim. Never reissue/retry once voice starts.
                            activity = candidate
                            epoch = current
                            ggufLoaded()
                            check(!WhisperSmallNative.debugLibraryLoaded())
                            evidence("actual_current_epoch_resident_gguf_loaded")
                            check(vm.createExperimentalShortVoiceDraft(context, epoch, true, LocalDictationLanguage.ENGLISH, tooLong) == null)
                            check(vm.createExperimentalShortVoiceDraft(context, epoch, false, LocalDictationLanguage.ENGLISH, notOptedIn) == null)
                            check(tooLong.all { it == 0.toShort() } && notOptedIn.all { it == 0.toShort() })
                            check(!vm.agentModelWork.blocksDiagnostic(false))
                            ggufLoaded()
                            evidence("actual_oversize_optout_refused_pcm_wiped_gguf_preserved")
                            transaction = checkNotNull(vm.createExperimentalShortVoiceDraft(context, epoch, true,
                                LocalDictationLanguage.ENGLISH, speech)) { "Transaction: guarded factory refused current live epoch" }
                            ordinaryBlocked()
                            accepted = true
                        }
                    }
                    accepted
                }
                lifecycleEvidence("voice_claimed", epoch !== initialEpoch)
                check(speech.all { it == 0.toShort() })
                ggufLoaded()
                evidence("actual_vm_transaction_reserved_before_native_release")
                val tx = checkNotNull(transaction)
                val future = worker.submit(Callable { tx.runWorker() })
                // Independently witness both leases held after actual GGUF
                // release, while the packaged private transaction is running.
                awaitState(25_000, "Did not witness simultaneous actual asset and runtime ownership") {
                    if (future.isDone || !ggufReleased()) return@awaitState false
                    val admission = WhisperVoiceAssetStore.acquireVerifiedLoad(context, true)
                    if (admission is VoiceAssetLoadAdmission.Ready) {
                        check(admission.lease.finish(true))
                        return@awaitState false
                    }
                    if (admission != VoiceAssetLoadAdmission.Busy) return@awaitState false
                    var blocked = false
                    inst.runOnMainSync {
                        if (!future.isDone && vm.agentModelWork.blocksDiagnostic(false)) {
                            ordinaryBlocked()
                            blocked = true
                        }
                    }
                    blocked
                }
                evidence("actual_gguf_released_while_asset_and_runtime_held")
                check(future.get(120, TimeUnit.SECONDS))
                check(ggufReleased() && WhisperSmallNative.debugLibraryLoaded() &&
                    WhisperSmallNative.debugProbeIdle(explicitOptIn = true))
                inst.runOnMainSync {
                    check(vm.ownsVoiceForegroundEpoch(epoch))
                    val outcome = tx.takeOutcome(epoch)
                    check(outcome is ShortVoiceOutcome.Draft && outcome.text.isNotBlank() && outcome.text.length <= 4096) {
                        "Actual packaged native transaction did not produce a bounded draft"
                    }
                    check(tx.takeOutcome(epoch) == null)
                    check(vm.chatState.composerText == composerBefore && !vm.chatState.isStreaming &&
                        !vm.uiState.isRunning && vm.activeEngine == null)
                    check(!vm.agentModelWork.blocksDiagnostic(false))
                    // No recognized text is logged, persisted or submitted.
                }
                val asset = WhisperVoiceAssetStore.acquireVerifiedLoad(context, true) as? VoiceAssetLoadAdmission.Ready
                    ?: error("Verified private asset lease did not reopen")
                check(asset.lease.finish(true))
                evidence("actual_packaged_vad_decode_one_shot_draft_both_leases_released")
            } finally { speech.fill(0); tooLong.fill(0); notOptedIn.fill(0) }
            loadGgufUnderOwner()
            check(WhisperSmallNative.debugProbeIdle(explicitOptIn = true))
            evidence("same_current_owner_actual_gguf_reloaded_whisper_idle")
            val cleanup = CompletableDeferred<Unit>()
            try {
                inst.runOnMainSync { check(vm.agentModelWork.track(cleanup)) }
                vm.llamaEngine.releaseForBackendSwitch().getOrThrow()
                check(vm.llamaEngine.hasConfirmedExclusiveRelease())
            } finally { cleanup.complete(Unit) }
            check(WhisperSmallNative.debugProbeIdle(explicitOptIn = true) && network.activeNetwork == null &&
                SilentExecAccessibilityService.get() == null)
            evidence("both_actual_runtimes_idle_offline_no_mic_or_submission")
        } finally {
            initialLease.complete(Unit) // also covers an assertion before native dispatch
            transaction?.cancel()
            worker.shutdown() // never interrupt a worker-owned native cleanup
            worker.awaitTermination(5, TimeUnit.SECONDS)
            inst.runOnMainSync { activity?.finish() }
            lifecycleEvidence("final_observation")
            application.unregisterActivityLifecycleCallbacks(observer)
        }
    }
}
