package com.silentexec.android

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
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Disposable offline emulator only. Uses the actual retained owner and its
 * GGUF JNI model, no voice native context, recording, UI speech route, or
 * loaded LiteRT model.
 */
class ExclusiveVoiceOwnerFixtureTest {
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) md.update(buffer, 0, n)
                }
            } finally { buffer.fill(0) }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Test fun actualOwnerExclusiveTransitionReleasesAndReloadsPinnedGguf() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("exclusiveVoiceOwnerFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(SilentExecAccessibilityService.get() == null)
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        val model = File(context.filesDir, "ci-exclusive-voice.gguf")
        check(model.isFile && sha(model) == "bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169")
        // Newly installed disposable APK; no auto-selected model may compete
        // with the explicit, tracked fixture load.
        val settings = AppSettings(context)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.activeModelFile = ""
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply {
            putString("exclusive_voice_owner", stage)
        })

        fun awaitState(timeoutMs: Long, label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                if (predicate()) return
                SystemClock.sleep(20)
            }
            throw AssertionError(label)
        }

        fun loaded() {
            check(vm.llamaEngine.isLoaded() && vm.llamaEngine.nativeIsLoaded())
            check(vm.llamaEngine.nativeGetActiveCtx() > 0 && vm.llamaEngine.nativeGetModelTrainCtx() > 0)
        }

        fun cleared() {
            check(vm.llamaEngine.hasConfirmedExclusiveRelease())
            check(!vm.llamaEngine.nativeIsLoaded() && vm.llamaEngine.nativeGetActiveCtx() == 0 &&
                vm.llamaEngine.nativeGetModelTrainCtx() == 0)
            // Only the idle LiteRT SDK-close/empty-handle contract is tested.
            check(vm.liteRtLmRuntime.hasConfirmedExclusiveRelease())
        }

        fun requireOrdinaryBlocked() {
            check(vm.agentModelWork.blocksDiagnostic(false))
            check(vm.agentModelWork.blocksRuntimeMutation(false, false, vm.chatModelWork))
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

        fun loadUnderActualOwner(assertBusyReservation: Boolean) {
            val lease = CompletableDeferred<Unit>()
            try {
                inst.runOnMainSync {
                    check(vm.hasRuntimeAdmission())
                    check(vm.agentModelWork.track(lease))
                    if (assertBusyReservation) {
                        check(vm.reserveExclusiveVoiceRuntime(explicitOptIn = true) == null)
                    }
                }
                check(vm.llamaEngine.loadModel(model, threads = 2, nCtx = 2048))
                loaded()
            } finally {
                lease.complete(Unit)
            }
            check(!vm.agentModelWork.hasOutstandingWork())
        }

        val executor = Executors.newSingleThreadExecutor()
        val ready = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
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
            inst.runOnMainSync {
                check(vm.reserveExclusiveVoiceRuntime(explicitOptIn = false) == null)
            }
            loadUnderActualOwner(assertBusyReservation = true)
            check(network.activeNetwork == null)
            evidence("actual_gguf_loaded_ordinary_worker_returned_opt_in_checked")

            inst.runOnMainSync {
                transition = checkNotNull(vm.reserveExclusiveVoiceRuntime(explicitOptIn = true))
                requireOrdinaryBlocked()
                check(vm.reserveExclusiveVoiceRuntime(explicitOptIn = true) == null)
            }
            val admitted = checkNotNull(transition)
            loaded() // reservation itself has never unloaded the model.
            evidence("exclusive_reserved_blocks_same_owner_with_resident_model")

            // Hold the real @Synchronized GGUF release monitor in this
            // instrumentation worker. The exclusive worker enters PREPARING
            // but cannot yet execute native unload. Read only its enum state
            // for deterministic phase evidence; no production test hook.
            val stateField = ExclusiveVoiceRuntimeTransition::class.java
                .getDeclaredField("state").apply { isAccessible = true }
            val state = stateField.get(admitted) as AtomicReference<*>
            val future = synchronized(vm.llamaEngine) {
                val worker = executor.submit(Callable {
                    val prepared = admitted.prepareOnWorker()
                    check(prepared == ExclusiveVoicePreparation.READY) { "Exclusive prepare not ready" }
                    try {
                        check(admitted.canLoadOnCurrentWorker())
                        cleared()
                        ready.countDown()
                        check(allowFinish.await(20, TimeUnit.SECONDS))
                        check(admitted.isCancelled() && !admitted.canLoadOnCurrentWorker())
                        cleared()
                    } finally {
                        // Fixture never opens a Whisper context. Same worker
                        // may attest that absence after actual resident release.
                        check(admitted.finishAfterVoiceCleanup(confirmedReleased = true))
                    }
                    true
                })
                awaitState(10_000, "Exclusive worker did not enter actual release preparation") {
                    state.get().toString() == "PREPARING"
                }
                check(!worker.isDone)
                loaded()
                // These are the same synchronized work admission APIs used by
                // Agent/Chat workers. Do not block the main thread on the held
                // native monitor merely to test the reservation.
                requireOrdinaryBlocked()
                evidence("exclusive_preparing_blocks_same_owner_before_real_unload")
                worker
            }
            check(ready.await(30, TimeUnit.SECONDS)) { "Actual resident release did not complete" }
            cleared()
            inst.runOnMainSync {
                requireOrdinaryBlocked()
                check(!admitted.canLoadOnCurrentWorker()) // foreign thread denied.
                admitted.cancel()
                requireOrdinaryBlocked()
            }
            evidence("actual_gguf_handles_cleared_litert_idle_contract_ready_and_cancel_block_work")
            allowFinish.countDown()
            check(future.get(30, TimeUnit.SECONDS))
            check(!vm.agentModelWork.blocksDiagnostic(false))
            check(network.activeNetwork == null)
            evidence("same_worker_confirmed_no_voice_context_released_exclusive_owner")

            loadUnderActualOwner(assertBusyReservation = true)
            evidence("same_owner_actual_gguf_reloaded_after_exclusive_release")
            val cleanup = CompletableDeferred<Unit>()
            try {
                inst.runOnMainSync { check(vm.agentModelWork.track(cleanup)) }
                vm.llamaEngine.releaseForBackendSwitch().getOrThrow()
                check(vm.llamaEngine.hasConfirmedExclusiveRelease())
            } finally { cleanup.complete(Unit) }
            check(network.activeNetwork == null && SilentExecAccessibilityService.get() == null)
            evidence("final_actual_gguf_unloaded_offline_no_voice_model")
        } finally {
            transition?.cancel()
            allowFinish.countDown()
            executor.shutdownNow()
            inst.runOnMainSync { activity?.finish() }
        }
    }
}
