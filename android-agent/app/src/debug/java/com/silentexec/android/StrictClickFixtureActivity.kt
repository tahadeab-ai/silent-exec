package com.silentexec.android

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.ConfirmedStrictSingleAction
import com.silentexec.android.exec.LocalLauncherIdentity
import com.silentexec.android.exec.LocalLauncherLookupRequest
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictActionReviewScope
import com.silentexec.android.exec.StrictClickFixtureEvidence
import com.silentexec.android.exec.StrictClickFixtureProfile
import com.silentexec.android.nlp.LlamaCppRuntime
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentModelWork
import com.silentexec.android.ui.SessionRuntimeOwner
import com.silentexec.android.ui.SessionProcessRuntime
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Debug-only, nonexported qualification host. Not MainActivity/product Chat
 * routing. Creation never authorizes a launch or a model call. Only a real
 * focused button click can approve this fixed synthetic one-click scope.
 */
class StrictClickFixtureActivity : ComponentActivity() {
    internal data class Completion(val approved: Boolean, val modelLoaded: Boolean,
                                   val evidence: StrictClickFixtureEvidence?, val failureKind: String?,
                                   val preparationStopAdmitted: Boolean = false, val ownerRetired: Boolean = false)
    companion object {
        internal val completion = AtomicReference<Completion?>(null)
        private val currentHost = AtomicReference<StrictClickFixtureActivity?>(null)
        internal const val PACKAGE_EXTRA = "fixture_package"
        private const val MODEL_BYTES = 1280835840L
        private const val MODEL_SHA = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"
    }

    private val owner = SessionRuntimeOwner(SessionProcessRuntime.gate, SessionProcessRuntime.cleanupExecutor)
    private val work = AgentModelWork(owner::reserve)
    private val preparingEngine = AtomicReference<AgentOrchestrator?>(null)
    private val preparationStop = AtomicBoolean(false)
    private val cancelLock = java.util.concurrent.locks.ReentrantLock()
    private val cancelDrained = cancelLock.newCondition()
    private var cancelAdmissionClosed = false
    private var cancellationsInFlight = 0
    internal fun hasTrackedPreparation(): Boolean =
        preparingEngine.get()?.let { activeEngine.get() === it && work.hasOutstandingWork() && owner.isActive() } == true
    private var ownsHost = false
    private val destroyed = AtomicBoolean(false)
    private val approved = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)
    private val currentScope = AtomicReference<StrictActionReviewScope?>(null)
    private val activeEngine = AtomicReference<AgentOrchestrator?>(null)
    private val stopped = AtomicBoolean(false)
    private lateinit var identity: LocalLauncherIdentity
    private lateinit var request: LocalLauncherLookupRequest
    private var stamp: LocalLauncherReviewStamp? = null
    private var approvalNanos = 0L
    private val session = UUID.randomUUID().toString()
    private lateinit var approve: Button
    private lateinit var description: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!StrictClickFixtureProfile.enabled(this) || savedInstanceState != null) {
            finish()
            return
        }
        if (!currentHost.compareAndSet(null, this)) {
            finish()
            return
        }
        ownsHost = true
        completion.set(null)
        val pkg = intent.getStringExtra(PACKAGE_EXTRA).orEmpty()
        identity = LocalLauncherIdentity(pkg, pkg + ".ToggleActivity")
        if (!StrictClickFixtureProfile.allowedIdentity(identity)) {
            finish()
            return
        }
        request = LocalLauncherLookupRequest("Open " + identity.packageName,
            offline = true, interactive = true, fastEnabled = true,
            freshUserSend = true, localLookupApproved = true)
        description = TextView(this).apply { text = "Verifying synthetic fixture installation" }
        approve = Button(this).apply {
            id = android.R.id.button1
            text = "Approve one synthetic click"
            isEnabled = false
        }
        val cancel = Button(this).apply {
            id = android.R.id.button2
            text = "Cancel or Stop"
            setOnClickListener { stopFixture() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            addView(description)
            addView(approve)
            addView(cancel)
        })
        approve.setOnClickListener { view -> approveActualButton(view) }
        lifecycleScope.launch {
            val reviewed = withContext(Dispatchers.IO) {
                AndroidExplicitAppLaunchDriver.captureReviewStamp(applicationContext, request, identity)
            }
            if (revoked.get() || isDestroyed || isFinishing || reviewed == null ||
                !StrictClickFixtureProfile.allowedStamp(this@StrictClickFixtureActivity, reviewed)) {
                if (!revoked.get()) completion.compareAndSet(null, Completion(false, false, null, "review_denied"))
                return@launch
            }
            stamp = reviewed
            description.text = "Synthetic target: ${reviewed.displayedLabel}\nPackage: ${identity.packageName}\n" +
                "Component: ${identity.activityName}\nAction: ${StrictClickFixtureProfile.ACTION_GOAL}\n" +
                "Approve this launch and at most one model-selected checkable click only."
            approve.isEnabled = true
        }
    }

    private fun validCurrentScope(): StrictActionReviewScope? {
        val elapsed = System.nanoTime() - approvalNanos
        return currentScope.get().takeIf {
            currentHost.get() === this && !destroyed.get() && !revoked.get() && !stopped.get() && elapsed >= 0 && elapsed < 300_000_000_000L
        }
    }

    private fun approveActualButton(view: View) {
        val reviewed = stamp ?: return
        if (!ownsHost || currentHost.get() !== this || view !== approve || !approve.isEnabled || !hasWindowFocus() || !approve.hasWindowFocus() ||
            isDestroyed || isFinishing || revoked.get() || work.hasOutstandingWork() ||
            SilentExecAccessibilityService.get() == null ||
            !StrictClickFixtureProfile.allowedStamp(this, reviewed) ||
            !approved.compareAndSet(false, true)) return
        if (!owner.tryAcquire()) {
            completion.set(Completion(true, false, null, "process_owner_denied"))
            return
        }
        val construction = owner.reserve() ?: run {
            completion.set(Completion(true, false, null, "owner_reservation_denied"))
            return
        }
        approvalNanos = System.nanoTime()
        val llama = OnDeviceLlamaEngine(applicationContext)
        val runtime = LlamaCppRuntime(llama)
        val launch = AndroidExplicitAppLaunchDriver.forApplication(applicationContext, request, reviewed,
            hostOwnedAndFocused = { validCurrentScope() != null },
            cancelled = { stopped.get() || validCurrentScope() == null })
        val scope = StrictActionReviewScope(this, work, runtime, session,
            request.goal + "\n" + StrictClickFixtureProfile.ACTION_GOAL, 0, reviewed, request.goal,
            StrictClickFixtureProfile.ACTION_GOAL, InferenceSource.OFFLINE, ExecutionMode.INTERACTIVE,
            true, true, StrictActionReviewScope.ClickScope.ONE_CHECKABLE_CLICK_ONLY)
        currentScope.set(scope)
        val confirmation = ConfirmedStrictSingleAction.fromFocusedFixtureApproval(this, view, scope, ::validCurrentScope,
            launch, readHost = {
                SilentExecAccessibilityService.get()?.observeFastLaunchForeground()
                    ?: ScreenObservation("", emptyList())
            })
        approve.isEnabled = false
        if (confirmation == null) {
            currentScope.set(null)
            owner.retire({}, { llama.closeAfterOwnerDrain() }) { closed ->
                completion.set(Completion(true, false, null, "confirmation_denied", ownerRetired = closed.isSuccess))
            }
            construction.close()
            return
        }
        val engine = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.INTERACTIVE
                fastRouterEnabled = true
            }, llamaEngine = llama, runtimeEngine = runtime, context = applicationContext,
            screenControlAvailable = { SilentExecAccessibilityService.get() != null })
        activeEngine.set(engine)
        val result = AtomicReference<Completion?>(null)
        val acknowledgedDrain = AtomicReference<Result<Unit>?>(null)
        val job = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var loaded = false
            try {
                check(owner.isActive() && work.hasOutstandingWork() && activeEngine.get() === engine)
                preparingEngine.set(engine)
                val file = File(applicationContext.filesDir, "ci-strict-click-fixture.gguf")
                val check = verifyModel(file)
                if (check != ModelCheck.VERIFIED) {
                    result.set(Completion(true, false, null, if (check == ModelCheck.STOPPED) "stopped_during_preparation" else "model_identity_denied"))
                    return@launch
                }
                if (preparationStop.get()) {
                    result.set(Completion(true, false, null, "stopped_during_preparation"))
                    return@launch
                }
                llama.strictGbnfGrammar = true
                loaded = llama.loadModel(file, threads = 2, nCtx = 4096) && llama.isLoaded()
                if (!loaded || runtime.activeContextLimit() != 4096) {
                    result.set(Completion(true, loaded, null, "model_not_ready"))
                    return@launch
                }
                if (validCurrentScope() == null) {
                    result.set(Completion(true, loaded, null, if (preparationStop.get()) "stopped_during_preparation" else "scope_revoked"))
                    return@launch
                }
                preparingEngine.compareAndSet(engine, null)
                if (preparationStop.get()) {
                    result.set(Completion(true, loaded, null, "stopped_during_preparation"))
                    return@launch
                }
                val evidence = engine.runStrictClickFixture(confirmation)
                result.set(Completion(true, true, evidence, null))
            } catch (_: Exception) {
                result.set(Completion(true, loaded, null, "worker_failed"))
            } finally {
                preparingEngine.compareAndSet(engine, null)
                currentScope.set(null)
                // Still on the original synchronous strict transaction worker.
                // Native inference has returned. Acknowledge terminal close
                // before releasing its thread-bound exact store lease.
                acknowledgedDrain.set(runCatching {
                    closeNativeCancelAdmissionAndDrain()
                    llama.closeAfterOwnerDrain().getOrThrow()
                    val prior = result.get()
                    if (prior?.evidence != null) {
                        check(engine.releaseStrictClickFixtureAfterRuntimeDrain())
                        result.set(prior.copy(evidence = prior.evidence.copy(exactLeaseReleased = true)))
                    }
                    Unit
                })
            }
        }
        if (!work.track(job)) {
            currentScope.set(null)
            job.cancel()
            owner.retire({}, { llama.closeAfterOwnerDrain() }) { closed ->
                if (closed.isSuccess) activeEngine.compareAndSet(engine, null)
                completion.set(Completion(true, false, null, "worker_not_tracked", ownerRetired = closed.isSuccess))
            }
            construction.close()
            return
        }
        job.invokeOnCompletion {
            // The actual counted worker and thread-bound transaction release
            // have completed. Retire the shared global owner with the exact
            // acknowledged result; the cleanup executor must not unload again
            // or touch the thread-bound transaction lease.
            owner.retire({}, {
                acknowledgedDrain.get() ?: Result.failure(IllegalStateException("No acknowledged worker drain"))
            }) { closed ->
                if (closed.isSuccess) activeEngine.compareAndSet(engine, null)
                if (currentHost.get() === this) {
                    val prior = result.get() ?: Completion(true, false, null, "worker_cancelled")
                    completion.set(if (closed.isSuccess) prior.copy(ownerRetired = true,
                        preparationStopAdmitted = preparationStop.get() && prior.failureKind == "stopped_during_preparation")
                        else Completion(true, false, null, "owner_cleanup_failed"))
                    if (destroyed.get() && closed.isSuccess) currentHost.compareAndSet(this, null)
                }
            }
        }
        construction.close()
        job.start()
    }

    private fun reserveNativeCancel(): AutoCloseable? {
        cancelLock.lock()
        try {
            if (cancelAdmissionClosed) return null
            val reservation = owner.reserve() ?: return null
            cancellationsInFlight++
            return reservation
        } finally { cancelLock.unlock() }
    }

    private fun finishNativeCancel(reservation: AutoCloseable) {
        try { reservation.close() } finally {
            cancelLock.lock()
            try {
                cancellationsInFlight--
                cancelDrained.signalAll()
            } finally { cancelLock.unlock() }
        }
    }

    // Never hold the cancellation lock during JNI or native terminal close.
    // Only the transaction worker waits, not the main thread. Its own
    // counted work is excluded; concurrent cancellation reservations drain.
    private fun closeNativeCancelAdmissionAndDrain() {
        cancelLock.lock()
        try {
            cancelAdmissionClosed = true
            while (cancellationsInFlight != 0) cancelDrained.awaitUninterruptibly()
        } finally { cancelLock.unlock() }
    }

    private enum class ModelCheck { VERIFIED, DENIED, STOPPED }

    private fun verifyModel(file: File): ModelCheck {
        val parent = applicationContext.filesDir.canonicalFile
        val exact = File(parent, file.name)
        if (file.canonicalFile != exact || !exact.isFile || exact.length() != MODEL_BYTES) return ModelCheck.DENIED
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        exact.inputStream().use { input ->
            while (true) {
                if (preparationStop.get()) return ModelCheck.STOPPED
                if (validCurrentScope() == null) return ModelCheck.DENIED
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return if (exact.length() == MODEL_BYTES &&
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == MODEL_SHA)
            ModelCheck.VERIFIED else ModelCheck.DENIED
    }

    private fun stopFixture() {
        if (!ownsHost || currentHost.get() !== this) return
        val engine = activeEngine.get()
        val reservation = if (engine == null) null else reserveNativeCancel()
        try {
            if (reservation != null && engine != null && preparingEngine.get() === engine &&
                work.hasOutstandingWork() && owner.isActive() &&
                engine.markStoppedDuringStrictClickFixturePreparation()) preparationStop.set(true)
            revoked.set(true)
            stopped.set(true)
            currentScope.set(null)
            if (::approve.isInitialized) approve.isEnabled = false
            if (engine != null) {
                val committed = engine.markCancelledOrReadCommittedStrictSingleClick()
                if (committed == null && reservation != null) engine.cancel()
                // Native cancellation owns an exact process reservation and
                // does not delete the original worker or its store claim.
            } else completion.compareAndSet(null, Completion(approved.get(), false, null, "cancelled_before_worker"))
        } finally {
            if (reservation != null) finishNativeCancel(reservation)
        }
    }

    private fun hostFocusLost() {
        if (!ownsHost || currentHost.get() !== this) return
        val engine = activeEngine.get()
        if (engine == null) {
            // No approved handoff in flight yet. Initial unapproved focus
            // acquisition is allowed, subsequent lost focus revokes review.
            if (approved.get() || stamp != null) revoked.set(true)
        } else if (!engine.strictSingleActionHostFocusLost()) {
            revoked.set(true)
            currentScope.set(null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) hostFocusLost()
    }
    override fun onPause() {
        hostFocusLost()
        super.onPause()
    }
    override fun onNewIntent(intent: android.content.Intent) {
        stopFixture()
        super.onNewIntent(intent)
    }
    override fun onDestroy() {
        destroyed.set(true)
        stopFixture()
        if (ownsHost && activeEngine.get() == null && !work.hasOutstandingWork())
            currentHost.compareAndSet(this, null)
        super.onDestroy()
    }
}
