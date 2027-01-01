package com.silentexec.android

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.LocalLauncherIdentity
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.exec.StrictCaptureOrigin
import com.silentexec.android.exec.StrictForegroundProposalContract as Proposal
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.exec.StrictGenericWindowIdentity
import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.SessionProcessRuntime
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Actual weighted native proposal inference against synthetic offered labels.
 * No Activity/Accessibility service, real installed app selection, real screen
 * capture, production consent UI or action dispatch is exercised here.
 * The exact job-owned GGUF bytes are verified by the isolated host harness.
 */
class IsolatedProposalWeightedFixtureTest {
    @Test
    fun sameLoadedChatMemoryAndPairedProposalOrdinalsRemainIsolated() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("proposalWeightedFixture") == "true")
        assertTrue(BuildConfig.DEBUG && OnDeviceLlamaEngine.isNativeLoaded)
        val context = inst.targetContext
        val modelFile = File(context.filesDir, "ci-native-proposal-fixture.gguf").canonicalFile
        assertTrue("Exact job-owned fixture file missing", modelFile.isFile && modelFile.length() == 1_280_835_840L)
        val stamp = checkNotNull(GgufFileStamp.read(modelFile))
        val gate = SessionProcessRuntime.gate
        val syntheticActivity = Any()
        var nativeWasEmpty = false
        var snapshotArmed = false
        var liveWorker: Thread? = null
        var stopDrainDeadline = 0L
        var generation = 0L
        var revision = 0L
        val memoryContext = 1024

        fun marker(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("proposal_weighted_fixture", value)
        })
        val capture = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeProposalFixtureCaptureChatStateForTest", String::class.java,
            java.lang.Long.TYPE, Integer.TYPE).apply { isAccessible = true }
        val verify = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeProposalFixtureVerifyChatStateForTest").apply { isAccessible = true }
        val active = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeProposalFixtureActiveEpochForTest").apply { isAccessible = true }
        val overlap = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeProposalFixtureStopOverlapEpochForTest").apply { isAccessible = true }
        val discard = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeProposalFixtureDiscardChatStateForTest").apply { isAccessible = true }
        val cancellationEpoch = OnDeviceLlamaEngine::class.java.getDeclaredMethod(
            "nativeGetCancellationEpoch").apply { isAccessible = true }
        val owner = checkNotNull(gate.tryAcquire()) { "Disposable process must have exactly one owner" }
        val runtime = OnDeviceLlamaEngine(context)
        fun <T> owned(block: () -> T): T {
            assertTrue("Exact fixture owner must remain active", gate.isActive(owner))
            val lease = checkNotNull(gate.tryStartWork(owner))
            return try { block() } finally { lease.close() }
        }
        fun drainStoppedWorker(worker: Thread) {
            if (stopDrainDeadline == 0L) {
                stopDrainDeadline = SystemClock.elapsedRealtime() + 90_000L
                runtime.cancel()
            }
            if (!worker.isAlive) return
            val remaining = stopDrainDeadline - SystemClock.elapsedRealtime()
            if (remaining > 0L) worker.join(remaining)
        }

        fun sameLoadedNativeModel() = owned {
            assertTrue("One actual loaded fixture model must remain", runtime.isLoadedFor(modelFile))
            assertTrue("Fixture stamp changed", GgufFileStamp.read(modelFile) == stamp)
            assertEquals(generation, runtime.nativeGetLoadedModelGeneration(stamp.canonicalPath))
            assertEquals(memoryContext, runtime.nativeGetActiveCtx())
            assertEquals(KvCacheQuant.Q4_0, runtime.loadedEffectiveKvQuant)
        }
        fun cacheUnchanged() {
            sameLoadedNativeModel()
            owned {
                assertTrue("Shared serialized memory, cache, generation, context or legacy debug state changed",
                    verify.invoke(runtime) as Boolean)
                assertEquals(0L, active.invoke(runtime) as Long)
            }
        }
        fun chatSeed(goal: String) {
            val prompt = PromptFormatter.buildChatMLPrompt(
                systemPrompt = "Answer the synthetic test question very briefly.",
                userQuery = goal, enableThinking = false, jsonPrefill = false)
            val result = owned {
                runtime.generateChatStreamCancellable(prompt, maxTokens = 16, temperature = 0.0f,
                    expectAraReason = false, expectedModelPath = stamp.canonicalPath,
                    expectedModelGeneration = generation, onToken = {},
                    isCancelled = { !gate.isActive(owner) })
            }
            assertTrue("Actual shared Chat generation did not return text",
                result.isSuccess && !result.getOrNull().isNullOrBlank())
            sameLoadedNativeModel()
        }
        fun nextOrigin() = Proposal.Origin(syntheticActivity, owner,
            StrictCaptureOrigin("synthetic-native-proposal", ++revision, 0L, "OFFLINE", "INTERACTIVE"),
            Proposal.ModelOrigin(stamp, generation, memoryContext, agentCompatible = true))
        fun session(origin: Proposal.Origin, goal: String, offer: Proposal.Offer) =
            checkNotNull(Proposal.Session.create(origin, goal, offer, SystemClock::elapsedRealtime))
        fun appStamp(name: String, label: String) = LocalLauncherReviewStamp(
            LocalLauncherIdentity("com.synthetic.proposal.$name", "com.synthetic.proposal.$name.Main"),
            label, 10001, 1L, 1L, 1L, "a".repeat(64))
        fun appOffer(vararg apps: LocalLauncherReviewStamp) =
            checkNotNull(Proposal.Offer.apps("com.synthetic.proposal.host", apps.toList()))
        fun controlOffer(vararg labels: String): Proposal.Offer {
            val identity = StrictGenericWindowIdentity("com.synthetic.proposal.target", 7, 1)
            fun frame() = StrictGenericPlanningResult.Ready(IndexedPlanningWindow(
                identity.packageName, identity.windowId, identity.orientation,
                labels.mapIndexed { index, label -> CompressedUiElement(
                    index + 11, "Switch", label, 100, 200 + index * 20,
                    true, false, false, true, false, false)
                }))
            // Two separate synthetic records for this model-only fixture. This
            // is not actual screen freshness or scoped reader proof.
            return checkNotNull(Proposal.Offer.controls(identity, frame(), frame()))
        }
        fun appCase(goal: String, expected: LocalLauncherReviewStamp, ordinal: Int,
                    offer: Proposal.Offer, markerName: String) {
            val origin = nextOrigin()
            val s = session(origin, goal, offer)
            try {
                val review = checkNotNull(s.review(origin))
                val req = checkNotNull(s.begin(origin, review))
                val result = owned { runtime.inferIsolatedProposal(req) { !gate.isActive(owner) } }
                cacheUnchanged()
                assertTrue("Actual app proposal did not produce exact selected ordinal",
                    result.getOrNull()?.contentEquals("{\"app\":$ordinal}".toByteArray(Charsets.UTF_8)) == true)
                val outcome = s.complete(origin, req, checkNotNull(result.getOrNull()))
                assertTrue("Actual app output did not parse as a review", outcome is Proposal.Outcome.AppReview)
                val picked = outcome as Proposal.Outcome.AppReview
                assertTrue("Wrong synthetic app review", picked.label == expected.displayedLabel &&
                    picked.appPackage == expected.identity.packageName)
                // Explicit synthetic review with an exact fixture stamp. No
                // platform requery or actual installed-app authority is claimed.
                assertTrue(s.confirmApp(origin, picked, expected) == expected)
                marker(markerName)
            } finally { s.close() }
        }
        fun controlCase(goal: String, label: String, ordinal: Int, offer: Proposal.Offer, markerName: String) {
            val origin = nextOrigin()
            val s = session(origin, goal, offer)
            try {
                val req = checkNotNull(s.begin(origin, checkNotNull(s.review(origin))))
                val result = owned { runtime.inferIsolatedProposal(req) { !gate.isActive(owner) } }
                cacheUnchanged()
                assertTrue("Actual control proposal did not produce exact selected ordinal",
                    result.getOrNull()?.contentEquals("{\"control\":$ordinal}".toByteArray(Charsets.UTF_8)) == true)
                val outcome = s.complete(origin, req, checkNotNull(result.getOrNull()))
                assertTrue("Wrong synthetic control suggestion",
                    outcome is Proposal.Outcome.ControlSuggestion && outcome.label == label)
                marker(markerName)
            } finally { s.close() }
        }

        try {
            owned {
                assertFalse("Fresh native process must not replace a prior loaded model", runtime.nativeIsLoaded())
                nativeWasEmpty = true
                val loaded = runtime.loadModel(modelFile, threads = 4, nCtx = memoryContext,
                    kvQuant = KvCacheQuant.Q4_0)
                assertTrue("Actual pinned fixture model failed to load", loaded)
                generation = runtime.nativeGetLoadedModelGeneration(stamp.canonicalPath)
                assertTrue(generation > 0L)
            }
            sameLoadedNativeModel()
            chatSeed("Reply with one short word: ready.")
            owned {
                assertTrue("Actual populated Chat state snapshot unavailable",
                    capture.invoke(runtime, stamp.canonicalPath, generation, memoryContext) as Boolean)
                snapshotArmed = true
            }
            cacheUnchanged()
            marker("actual_one_loaded_chat_model_and_memory_snapshot")

            val calendar = appStamp("calendar", "Calendar")
            val notes = appStamp("notes", "Notes")
            appCase("I need the calendar app to organize an appointment.", calendar, 1,
                appOffer(calendar, notes), "actual_en_app_ordinal1_cache_unchanged")
            val calendarAr = appStamp("calendar", "التقويم")
            val notesAr = appStamp("notes", "الملاحظات")
            appCase("أحتاج تطبيق التقويم لترتيب موعد.", calendarAr, 2,
                appOffer(notesAr, calendarAr), "actual_ar_app_ordinal2_cache_unchanged")
            controlCase("Suggest the control for sound alerts.", "Sound alerts", 2,
                controlOffer("Auto rotation", "Sound alerts"), "actual_en_control_ordinal2_cache_unchanged")
            controlCase("اقترح عنصر التحكم في التنبيهات الصوتية.", "التنبيهات الصوتية", 1,
                controlOffer("التنبيهات الصوتية", "التدوير التلقائي"), "actual_ar_control_ordinal1_cache_unchanged")

            val abstainOrigin = nextOrigin()
            val abstain = session(abstainOrigin, "I need an app for listening to music.",
                appOffer(appStamp("camera", "Camera"), appStamp("calculator", "Calculator")))
            try {
                val req = checkNotNull(abstain.begin(abstainOrigin, checkNotNull(abstain.review(abstainOrigin))))
                val result = owned { runtime.inferIsolatedProposal(req) { !gate.isActive(owner) } }
                cacheUnchanged()
                assertTrue("Actual no-match proposal must abstain",
                    result.getOrNull()?.contentEquals("{\"abstain\":true}".toByteArray(Charsets.UTF_8)) == true)
                assertEquals(Proposal.Outcome.Unavailable.ABSTAINED,
                    abstain.complete(abstainOrigin, req, checkNotNull(result.getOrNull())))
                marker("actual_no_match_abstain_cache_unchanged")
            } finally { abstain.close() }

            assertEquals("No earlier private Stop overlap receipt is allowed", 0L,
                owned { overlap.invoke(runtime) as Long })
            val stopOrigin = nextOrigin()
            val stop = session(stopOrigin, "Suggest the control for the audible sound alerts, not display rotation or other device settings.",
                controlOffer("Auto rotation", "Bluetooth", "Brightness", "Airplane mode",
                    "Sound alerts", "Battery saver", "Dark theme", "Keyboard"))
            val stopRequest = checkNotNull(stop.begin(stopOrigin, checkNotNull(stop.review(stopOrigin))))
            val stopped = AtomicBoolean(false)
            val completed = AtomicReference<Result<ByteArray>?>(null)
            val lease = checkNotNull(gate.tryStartWork(owner))
            val worker = Thread({
                try {
                    completed.set(runtime.inferIsolatedProposal(stopRequest) { stopped.get() || !gate.isActive(owner) })
                } finally { lease.close() }
            }, "synthetic-proposal-stop-worker")
            liveWorker = worker
            var workerStarted = false
            try {
                worker.start()
                workerStarted = true
                val deadline = SystemClock.elapsedRealtime() + 60_000L
                var observedEpoch = 0L
                while (worker.isAlive && SystemClock.elapsedRealtime() < deadline) {
                    val epoch = owned { active.invoke(runtime) as Long }
                    if (epoch > 0L) { observedEpoch = epoch; break }
                    SystemClock.sleep(5L)
                }
                assertTrue("No actual native private generation was observed; Stop remains unqualified",
                    observedEpoch > 0L && worker.isAlive)
                // Revoke publication before signalling the exact owner's
                // native cancellation epoch. No artificial decode delay.
                stop.close()
                stopped.set(true)
                drainStoppedWorker(worker)
                assertFalse("Actual stopped private worker did not drain", worker.isAlive)
                assertTrue("Actual native cancellation epoch must advance",
                    owned { (cancellationEpoch.invoke(runtime) as Long) > observedEpoch })
                // Native sampled the same active epoch before and after the
                // atomic cancel increment, and it matched the invalidated
                // epoch. This is overlap evidence, not CPU callback proof.
                assertEquals("Private invocation must overlap the actual cancel increment", observedEpoch,
                    owned { overlap.invoke(runtime) as Long })
                assertTrue("Stopped actual private generation must not publish",
                    completed.get()?.isFailure == true)
                assertEquals(Proposal.Outcome.Unavailable.STALE_OR_STOPPED,
                    stop.complete(stopOrigin, stopRequest, byteArrayOf()))
                cacheUnchanged()
                marker("actual_private_generation_cancel_increment_overlap_drained_cache_unchanged")
            } finally {
                stop.close()
                stopped.set(true)
                if (!workerStarted) lease.close()
                else drainStoppedWorker(worker)
                if (!worker.isAlive) liveWorker = null
            }
            assertTrue("Original shared memory snapshot must retire before further Chat",
                owned { discard.invoke(runtime) as Boolean })
            snapshotArmed = false
            chatSeed("Now reply with one short word: done.")
            marker("actual_chat_after_proposals_same_generation")
        } finally {
            // Never unload/close native resources while a real worker is live.
            val worker = liveWorker
            if (worker?.isAlive == true) {
                drainStoppedWorker(worker)
                assertFalse("Uncertain private worker drain; do not retire runtime", worker.isAlive)
            }
            if (snapshotArmed) {
                assertTrue("Synthetic state snapshot cleanup failed", owned { discard.invoke(runtime) as Boolean })
            }
            var released = false
            assertTrue("Exact runtime owner retirement was not admitted", gate.beginRetirement(owner) {
                val closed = runtime.closeAfterOwnerDrain().isSuccess
                released = closed && gate.finishRetirement(owner, true)
            })
            assertTrue("Owner did not retire after actual resource drain", released && !gate.isActive(owner))
            if (nativeWasEmpty) assertFalse("Owned native model remains after retirement", runtime.nativeIsLoaded())
        }
        marker("actual_owner_retired_native_model_unloaded")
    }
}
