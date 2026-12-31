package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Direction
import com.silentexec.android.exec.StrictGenericActionGate.Effect
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.Proof
import com.silentexec.android.exec.StrictGenericActionGate.Request
import com.silentexec.android.exec.StrictGenericActionGate.Target
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import com.silentexec.android.exec.StrictGenericActionGate.ToggleState
import com.silentexec.android.exec.StrictGenericDirectAttempt.AdmissionFence
import com.silentexec.android.exec.StrictGenericDirectAttempt.AdmissionState
import com.silentexec.android.exec.StrictGenericDirectAttempt.Capability
import com.silentexec.android.exec.StrictGenericDirectAttempt.PostObservation
import com.silentexec.android.exec.StrictGenericDirectAttempt.PostconditionBudget
import com.silentexec.android.exec.StrictGenericDirectAttempt.PreparedUnique
import com.silentexec.android.exec.StrictGenericDirectAttempt.Result
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import org.junit.Assert.*
import org.junit.Test

class StrictGenericDirectAttemptTest {
    private val gate = StrictGenericActionGate
    private val click = CompressedUiElement(1, "CheckBox", "Fixture option", 20, 40,
        true, false, false, true, false, false, "fixture:id/check")
    private val input = CompressedUiElement(2, "EditText", "Fixture query", 20, 80,
        false, true, false, false, false, false, "fixture:id/input")
    private val scroll = CompressedUiElement(3, "ListView", "Fixture list", 40, 100,
        false, false, true, false, true, false, "fixture:id/list")
    private val window = IndexedPlanningWindow("fixture.app", 7, 1, listOf(click, input, scroll))
    private val offered = CompactAgentTargetAdmission(setOf(1, 2, 3), setOf(1), setOf(2))
    private fun ready(w: IndexedPlanningWindow = window) = StrictGenericPlanningResult.Ready(w)
    private fun clickTicket(w: IndexedPlanningWindow = window) =
        checkNotNull(gate.bind(ready(w), offered, Request(Kind.CLICK, Target.Id(1))))
    private fun typeTicket(payload: String = "fixture") =
        checkNotNull(gate.bind(ready(), offered, Request(Kind.TYPE, Target.Id(2), typedPayload = payload)))
    private fun scrollTicket() = checkNotNull(gate.bind(ready(), offered,
        Request(Kind.SCROLL, Target.Id(3), Direction.FORWARD), directIndexedScrollEnabled = true))
    private val allowed = AdmissionState(true, true, true, false)
    private val normalFence = AdmissionFence { commit -> commit(allowed) }

    private inner class Driver(private val ticket: Ticket) : StrictGenericDirectAttempt.Driver<String> {
        var prepares = 0
        var clicks = 0
        var types = 0
        var posts = 0
        var payload: String? = null
        var readyBefore = ready()
        var boundKey = ticket.nodeKey
        var caps = setOf(Capability.ACTION_CLICK, Capability.ACTION_SET_TEXT)
        var prepareAvailable = true
        var directAck = true
        var directFailure = false
        var consumeReceipt = true
        var afterPrepare: () -> Unit = {}
        var beforeAction: () -> Unit = {}
        var afterAction: () -> Unit = {}
        private lateinit var preparedCancelled: () -> Boolean
        var observe: (PreparedUnique<String>, AttemptReceipt, PostconditionBudget) -> PostObservation? =
            { _, receipt, _ ->
                PostObservation(ready(), when (ticket.kind) {
                    Kind.CLICK -> Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey,
                        ToggleState(false, null), ToggleState(true, null))
                    Kind.TYPE -> Proof.TypeReadback(receipt, ready(), ready(), ticket.nodeKey, checkNotNull(payload))
                    Kind.SCROLL -> error("Scroll is not implemented in this stage")
                })
            }

        override fun prepare(ticket: Ticket, cancelled: () -> Boolean): PreparedUnique<String>? {
            prepares++
            preparedCancelled = cancelled
            afterPrepare()
            return if (prepareAvailable) PreparedUnique(readyBefore, boundKey, "exact-fixture-node", caps) else null
        }
        override fun click(binding: String, receipt: AttemptReceipt): Boolean {
            assertSame(ticket, receipt.ticket)
            assertTrue(ticket.ownsReceipt(receipt) && receipt.wasBegun())
            assertEquals(readyBefore.planningWindow, receipt.before)
            if (consumeReceipt) assertTrue(receipt.consumeDirectAttempt())
            assertEquals("exact-fixture-node", binding)
            beforeAction()
            if (preparedCancelled()) return false
            clicks++
            afterAction()
            if (directFailure) throw IllegalStateException("synthetic platform failure")
            return directAck
        }
        override fun setText(binding: String, exactPayload: String, receipt: AttemptReceipt): Boolean {
            assertSame(ticket, receipt.ticket)
            assertTrue(ticket.ownsReceipt(receipt) && receipt.wasBegun())
            assertEquals(readyBefore.planningWindow, receipt.before)
            if (consumeReceipt) assertTrue(receipt.consumeDirectAttempt(exactPayload))
            assertEquals("exact-fixture-node", binding)
            beforeAction()
            if (preparedCancelled()) return false
            types++
            payload = exactPayload
            afterAction()
            if (directFailure) throw IllegalStateException("synthetic platform failure")
            return directAck
        }
        override fun observeAfter(binding: PreparedUnique<String>, receipt: AttemptReceipt,
                                  budget: PostconditionBudget): PostObservation? {
            posts++
            assertEquals("exact-fixture-node", binding.rawBinding)
            return observe(binding, receipt, budget)
        }
    }

    private fun assertAdmitted(result: Result, expected: Effect): AttemptReceipt {
        assertTrue(result is Result.Admitted)
        result as Result.Admitted
        assertEquals(expected, result.effect)
        return result.receipt
    }

    @Test fun exactClickRunsOneDirectActionAndOneScopedProof() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        var fenceCalls = 0
        val attempt = StrictGenericDirectAttempt(ticket, driver)
        val result = attempt.run(cancelled = { false }, fence = AdmissionFence { commit ->
            fenceCalls++
            assertEquals(0, driver.clicks)
            val receipt = checkNotNull(commit(allowed))
            assertTrue(receipt.wasBegun())
            receipt
        })
        assertAdmitted(result, Effect.VERIFIED_PROGRESS)
        assertEquals(1, fenceCalls)
        assertEquals(1, driver.prepares)
        assertEquals(1, driver.clicks)
        assertEquals(0, driver.types)
        assertEquals(1, driver.posts)
        assertEquals(Result.AlreadyInvoked, attempt.run(cancelled = { false }, fence = normalFence))
        assertEquals(1, driver.clicks)
    }

    @Test fun exactTypedPayloadWithIdempotentSnapshotIsVerifiedWithoutEnter() {
        val ticket = typeTicket("fixture")
        val driver = Driver(ticket)
        val result = StrictGenericDirectAttempt(ticket, driver).run("fixture", { false }, normalFence)
        assertAdmitted(result, Effect.VERIFIED_PROGRESS)
        assertEquals("fixture", driver.payload)
        assertEquals(1, driver.types)
        assertEquals(0, driver.clicks)
        assertEquals(1, driver.posts)
        assertFalse(result.toString().contains("fixture"))
    }

    @Test fun wrongCapabilityWrongBindingAndStaleReadyNeverDispatch() {
        fun exercise(change: (Driver) -> Unit) {
            val ticket = clickTicket()
            val driver = Driver(ticket).also(change)
            assertEquals(Result.NoDispatch, StrictGenericDirectAttempt(ticket, driver).run(
                cancelled = { false }, fence = normalFence))
            assertEquals(0, driver.clicks)
            assertEquals(0, driver.types)
            assertEquals(0, driver.posts)
        }
        exercise { it.caps = setOf(Capability.ACTION_SET_TEXT) }
        exercise { it.boundKey = typeTicket().nodeKey }
        exercise { it.prepareAvailable = false }
        exercise { it.readyBefore = ready(window.copy(windowId = 8)) }
    }

    @Test fun payloadMismatchAndUnsupportedScrollDeniedBeforeDriverOrFence() {
        val typed = typeTicket()
        val typedDriver = Driver(typed)
        val noFence = AdmissionFence { throw AssertionError("Denied preflight reached fence") }
        assertEquals(Result.NoDispatch, StrictGenericDirectAttempt(typed, typedDriver).run("changed", { false }, noFence))
        assertEquals(0, typedDriver.prepares)
        val scroller = scrollTicket()
        val scrollDriver = Driver(scroller)
        assertEquals(Result.NoDispatch, StrictGenericDirectAttempt(scroller, scrollDriver).run(cancelled = { false }, fence = noFence))
        assertEquals(0, scrollDriver.prepares)
    }

    @Test fun cancellationBeforePreparationOrClaimAndPolicyDenialNoDispatch() {
        fun exercise(cancelBefore: Boolean, cancelAtPrepare: Boolean, state: AdmissionState) {
            val ticket = clickTicket()
            val driver = Driver(ticket)
            var stopped = cancelBefore
            driver.afterPrepare = { if (cancelAtPrepare) stopped = true }
            assertEquals(Result.NoDispatch, StrictGenericDirectAttempt(ticket, driver).run(
                cancelled = { stopped }, fence = AdmissionFence { commit -> commit(state) }))
            assertEquals(0, driver.clicks)
            assertEquals(0, driver.posts)
        }
        exercise(true, false, allowed)
        exercise(false, true, allowed)
        exercise(false, false, allowed.copy(cancelled = true))
        exercise(false, false, allowed.copy(serviceConnected = false))
        exercise(false, false, allowed.copy(policyAndApprovalCurrent = false))
        exercise(false, false, allowed.copy(checkpointCurrent = false))
    }

    @Test fun stopAfterClaimBeforeActionRetainsAdmittedUncertainty() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        var stopped = false
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { stopped },
            fence = AdmissionFence { commit ->
                val receipt = checkNotNull(commit(allowed))
                stopped = true
                receipt
            })
        assertAdmitted(result, Effect.UNCERTAIN)
        assertEquals(0, driver.clicks)
        assertEquals(0, driver.posts)
    }

    @Test fun duplicateFenceCallbackAfterBeginIsUncertainWithoutAction() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = AdmissionFence { commit ->
                val receipt = checkNotNull(commit(allowed))
                assertNull(commit(allowed))
                receipt
            })
        assertAdmitted(result, Effect.UNCERTAIN)
        assertEquals(0, driver.clicks)
        assertEquals(0, driver.posts)
    }

    @Test fun callbackAfterReturnCannotDispatchAgain() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        lateinit var late: (AdmissionState) -> AttemptReceipt?
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = AdmissionFence { commit ->
                late = commit
                checkNotNull(commit(allowed))
            })
        assertAdmitted(result, Effect.VERIFIED_PROGRESS)
        assertNull(late(allowed))
        assertEquals(1, driver.clicks)
        assertEquals(1, driver.posts)
    }

    @Test fun swappedOrThrowingFenceAfterBeginNeverDispatchesAndIsUncertain() {
        val otherTicket = clickTicket()
        val other = checkNotNull(gate.claim(otherTicket, ready(), serviceConnected = true,
            policyAndApprovalCurrent = true, checkpointCurrent = true, cancelled = false))
        assertTrue(other.beginAttempt(false))
        fun exercise(mode: Int) {
            val ticket = clickTicket()
            val driver = Driver(ticket)
            val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
                fence = AdmissionFence { commit ->
                    checkNotNull(commit(allowed))
                    when (mode) {
                        0 -> other
                        1 -> null
                        else -> throw IllegalStateException("synthetic fence failure")
                    }
                })
            val issued = assertAdmitted(result, Effect.UNCERTAIN)
            assertNotSame(other, issued)
            assertEquals(0, driver.clicks)
            assertEquals(0, driver.posts)
        }
        exercise(0)
        exercise(1)
        exercise(2)
    }

    @Test fun directFalseThrowOrCancellationAfterActionNeverRetriesOrReadsAfter() {
        fun exercise(change: (Driver) -> Unit, cancelAfter: Boolean = false) {
            val ticket = clickTicket()
            val driver = Driver(ticket).also(change)
            var stopped = false
            driver.afterAction = { if (cancelAfter) stopped = true }
            assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run(
                cancelled = { stopped }, fence = normalFence), Effect.UNCERTAIN)
            assertEquals(1, driver.clicks)
            assertEquals(0, driver.types)
            assertEquals(0, driver.posts)
        }
        exercise({ it.directAck = false })
        exercise({ it.directFailure = true })
        exercise({}, cancelAfter = true)
    }

    @Test fun acknowledgedDriverWithoutReceiptConsumptionIsUncertainAndNotObserved() {
        val ticket = clickTicket()
        val driver = Driver(ticket).also { it.consumeReceipt = false }
        assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = normalFence), Effect.UNCERTAIN)
        assertEquals(1, driver.clicks)
        assertEquals(0, driver.posts)
    }

    @Test fun missingWrongReceiptOrUnrelatedStateProofRemainsUncertain() {
        val otherTicket = clickTicket()
        val other = checkNotNull(gate.claim(otherTicket, ready(), serviceConnected = true,
            policyAndApprovalCurrent = true, checkpointCurrent = true, cancelled = false))
        assertTrue(other.beginAttempt(false))
        fun exercise(mode: Int) {
            val ticket = clickTicket()
            val driver = Driver(ticket)
            driver.observe = { _, receipt, _ ->
                when (mode) {
                    0 -> null
                    1 -> PostObservation(ready(), Proof.ClickState(other, ready(), ready(), ticket.nodeKey,
                        ToggleState(false, null), ToggleState(true, null)))
                    else -> PostObservation(ready(), Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey,
                        ToggleState(false, null), ToggleState(false, null)))
                }
            }
            assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run(
                cancelled = { false }, fence = normalFence), Effect.UNCERTAIN)
            assertEquals(1, driver.clicks)
            assertEquals(1, driver.posts)
        }
        exercise(0)
        exercise(1)
        exercise(2)
    }

    @Test fun latePostReadRejectedAndFurtherBoundedReadsCannotStart() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        var now = 10L
        var reads = 0
        driver.observe = { _, receipt, budget ->
            assertEquals(2_500L, budget.remainingMillis())
            runCatching { budget.read { reads++; now += 2_500_000_000L } }
            assertEquals(0L, budget.remainingMillis())
            runCatching { budget.read { reads++ } }
            PostObservation(ready(), Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey,
                ToggleState(false, null), ToggleState(true, null)))
        }
        assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run(
            cancelled = { false }, fence = normalFence, nowNanos = { now }), Effect.UNCERTAIN)
        assertEquals(1, reads)
        assertEquals(1, driver.clicks)
        assertEquals(1, driver.posts)
    }

    @Test fun crossThreadFenceCommitIsRejectedBeforeAnyAction() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = AdmissionFence { commit ->
                val foreign = java.util.concurrent.atomic.AtomicReference<AttemptReceipt?>()
                Thread { foreign.set(commit(allowed)) }.also { it.start(); it.join() }
                foreign.get()
            })
        assertEquals(Result.NoDispatch, result)
        assertEquals(0, driver.clicks)
        assertEquals(0, driver.posts)
    }

    @Test fun mixedOffThreadViolationBeforeValidClaimDeniesAndAfterClaimIsUncertain() {
        fun exercise(beforeValid: Boolean) {
            val ticket = clickTicket()
            val driver = Driver(ticket)
            val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
                fence = AdmissionFence { commit ->
                    val foreign = java.util.concurrent.atomic.AtomicReference<AttemptReceipt?>()
                    fun offThread() {
                        Thread { foreign.set(commit(allowed)) }.also { it.start(); it.join() }
                        assertNull(foreign.get())
                    }
                    if (beforeValid) offThread()
                    val valid = commit(allowed)
                    if (!beforeValid) offThread()
                    valid
                })
            if (beforeValid) assertEquals(Result.NoDispatch, result)
            else assertAdmitted(result, Effect.UNCERTAIN)
            assertEquals(0, driver.clicks)
            assertEquals(0, driver.posts)
        }
        exercise(true)
        exercise(false)
    }

    @Test fun observableLateViolationDuringFinalReproofCancelsBeforeDirectEffect() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        lateinit var late: (AdmissionState) -> AttemptReceipt?
        driver.beforeAction = { assertNull(late(allowed)) }
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = AdmissionFence { commit ->
                late = commit
                checkNotNull(commit(allowed))
            })
        assertAdmitted(result, Effect.UNCERTAIN)
        assertEquals(0, driver.clicks)
        assertEquals(0, driver.posts)
    }

    @Test fun observableLateViolationDuringPostProofDowngradesAcknowledgedEffect() {
        val ticket = clickTicket()
        val driver = Driver(ticket)
        lateinit var late: (AdmissionState) -> AttemptReceipt?
        driver.observe = { _, receipt, _ ->
            assertNull(late(allowed))
            PostObservation(ready(), Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey,
                ToggleState(false, null), ToggleState(true, null)))
        }
        val result = StrictGenericDirectAttempt(ticket, driver).run(cancelled = { false },
            fence = AdmissionFence { commit ->
                late = commit
                checkNotNull(commit(allowed))
            })
        assertAdmitted(result, Effect.UNCERTAIN)
        assertEquals(1, driver.clicks)
        assertEquals(1, driver.posts)
    }

    @Test fun sameAppNewWindowNeedsIndependentlyBoundExpectedMarker() {
        val marker = StrictGenericActionGate.ExpectedClickMarker("fixture-dialog", true)
        val ticket = checkNotNull(gate.bind(ready(), offered,
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = marker)))
        val driver = Driver(ticket)
        val next = ready(window.copy(windowId = 8))
        driver.observe = { _, receipt, budget ->
            budget.read {
                PostObservation(next, Proof.ClickMarker(receipt, ready(), next,
                    emptySet(), setOf(marker.key)))
            }
        }
        assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run(
            cancelled = { false }, fence = normalFence), Effect.VERIFIED_PROGRESS)
        assertEquals(1, driver.clicks)
        assertEquals(1, driver.posts)
    }

    @Test fun exactReadbackMismatchAfterAcknowledgmentDoesNotFallbackOrRetry() {
        val ticket = typeTicket("fixture")
        val driver = Driver(ticket)
        driver.observe = { _, receipt, _ ->
            PostObservation(ready(), Proof.TypeReadback(receipt, ready(), ready(), ticket.nodeKey, "other"))
        }
        assertAdmitted(StrictGenericDirectAttempt(ticket, driver).run("fixture", { false }, normalFence), Effect.UNCERTAIN)
        assertEquals(1, driver.types)
        assertEquals(0, driver.clicks)
        assertEquals(1, driver.posts)
    }

    private fun markerRun(cancelled: () -> Boolean = { false }, fence: AdmissionFence = normalFence,
                          verified: Boolean = true):
        Triple<Driver, StrictGenericDirectAttempt<String>, Result.Admitted> {
        val marker = StrictGenericActionGate.ExpectedClickMarker("OPEN_SEARCH_INPUT", false)
        val ticket = checkNotNull(gate.bind(ready(), offered,
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = marker)))
        val driver = Driver(ticket)
        driver.observe = { _, receipt, _ ->
            PostObservation(ready(), Proof.ClickMarker(receipt, ready(), ready(), emptySet(),
                if (verified) setOf(marker.key) else emptySet()))
        }
        val attempt = StrictGenericDirectAttempt(ticket, driver)
        val result = attempt.run(cancelled = cancelled, fence = fence) as Result.Admitted
        return Triple(driver, attempt, result)
    }

    @Test fun verifiedMarkerSettlementRequiresExactRunnerDriverAndResultReferents() {
        val (driver, attempt, result) = markerRun()
        assertEquals(Effect.VERIFIED_PROGRESS, result.effect)
        assertTrue(checkNotNull(attempt.consumeVerifiedMarkerSettlement(driver, result))())
        assertNull(attempt.consumeVerifiedMarkerSettlement(driver, result))

        val (d2, a2, r2) = markerRun()
        assertNull(a2.consumeVerifiedMarkerSettlement(d2, Result.Admitted(r2.receipt, r2.effect)))
        assertNull(a2.consumeVerifiedMarkerSettlement(d2, r2))

        val (d3, a3, r3) = markerRun()
        assertNull(a3.consumeVerifiedMarkerSettlement(d2, r3))
        assertNull(a3.consumeVerifiedMarkerSettlement(d3, r3))

        val (d4, a4, r4) = markerRun(verified = false)
        assertEquals(Effect.UNCERTAIN, r4.effect)
        assertNull(a4.consumeVerifiedMarkerSettlement(d4, Result.Admitted(r4.receipt, Effect.VERIFIED_PROGRESS)))
        val ordinary = clickTicket()
        val ordinaryDriver = Driver(ordinary)
        val ordinaryAttempt = StrictGenericDirectAttempt(ordinary, ordinaryDriver)
        val ordinaryResult = ordinaryAttempt.run(cancelled = { false }, fence = normalFence) as Result.Admitted
        assertEquals(Effect.VERIFIED_PROGRESS, ordinaryResult.effect)
        assertNull(ordinaryAttempt.consumeVerifiedMarkerSettlement(ordinaryDriver, ordinaryResult))
    }

    @Test fun markerSettlementRevokesOnStopOrObservableLateInvalidFenceCallback() {
        var stopped = false
        val (driver, attempt, result) = markerRun(cancelled = { stopped })
        stopped = true
        assertNull(attempt.consumeVerifiedMarkerSettlement(driver, result))

        stopped = false
        lateinit var late: (AdmissionState) -> AttemptReceipt?
        val (d2, a2, r2) = markerRun(cancelled = { stopped }, fence = AdmissionFence { commit ->
            late = commit
            commit(allowed)
        })
        val stillCurrent = checkNotNull(a2.consumeVerifiedMarkerSettlement(d2, r2))
        assertTrue(stillCurrent())
        assertNull(late(allowed))
        assertFalse(stillCurrent())

        val (d3, a3, r3) = markerRun(cancelled = { stopped })
        val current = checkNotNull(a3.consumeVerifiedMarkerSettlement(d3, r3))
        assertTrue(current())
        stopped = true
        assertFalse(current())
        stopped = false
        assertFalse(current()) // once observed, revocation cannot be restored
    }

    private data class SingleClickRun(
        val lock: Any,
        val driver: Driver,
        val attempt: StrictGenericDirectAttempt<String>,
        val result: Result.Admitted
    )

    private fun singleClickRun(
        cancelled: () -> Boolean = { false },
        checkedTransition: Boolean = true,
        rememberCommit: (((AdmissionState) -> AttemptReceipt?) -> Unit)? = null
    ): SingleClickRun {
        val lock = Any()
        val ticket = clickTicket()
        val driver = Driver(ticket)
        driver.beforeAction = { assertFalse(Thread.holdsLock(lock)) }
        driver.observe = { _, receipt, _ ->
            assertFalse(Thread.holdsLock(lock))
            PostObservation(ready(), Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey,
                ToggleState(false, false),
                if (checkedTransition) ToggleState(true, false) else ToggleState(false, true)))
        }
        val attempt = StrictGenericDirectAttempt(ticket, driver, lock)
        val result = attempt.run(cancelled = cancelled, fence = AdmissionFence { commit ->
            synchronized(lock) {
                rememberCommit?.invoke(commit)
                commit(allowed)
            }
        }) as Result.Admitted
        assertEquals(1, driver.clicks)
        assertEquals(1, driver.posts)
        return SingleClickRun(lock, driver, attempt, result)
    }

    private fun consumeSingle(run: SingleClickRun, result: Result.Admitted = run.result,
                              driver: Driver = run.driver, receipt: AttemptReceipt = run.result.receipt): Boolean =
        synchronized(run.lock) {
            run.attempt.consumeVerifiedSingleClickSettlement(driver, receipt, result, run.lock)
        }

    @Test fun ordinaryCheckedTransitionAuthenticatesExactReturnedRunnerReferentOnce() {
        val run = singleClickRun()
        assertEquals(Effect.VERIFIED_PROGRESS, run.result.effect)
        assertTrue(consumeSingle(run))
        assertFalse(consumeSingle(run))
        assertEquals(1, run.driver.clicks)
    }

    @Test fun forgedResultForeignDriverOrWrongReceiptBurnsOrdinarySettlement() {
        val forged = singleClickRun()
        assertFalse(consumeSingle(forged, Result.Admitted(forged.result.receipt, forged.result.effect)))
        assertFalse(consumeSingle(forged))

        val foreign = singleClickRun()
        assertFalse(consumeSingle(foreign, driver = forged.driver))
        assertFalse(consumeSingle(foreign))

        val wrong = singleClickRun()
        assertFalse(consumeSingle(wrong, receipt = forged.result.receipt))
        assertFalse(consumeSingle(wrong))
    }

    @Test fun ordinarySettlementRequiresExactPredeclaredLockAndHeldAtConsumption() {
        val unlocked = singleClickRun()
        assertFalse(unlocked.attempt.consumeVerifiedSingleClickSettlement(
            unlocked.driver, unlocked.result.receipt, unlocked.result, unlocked.lock))
        assertFalse(consumeSingle(unlocked))

        val wrongLock = Any()
        val other = singleClickRun()
        synchronized(wrongLock) {
            assertFalse(other.attempt.consumeVerifiedSingleClickSettlement(
                other.driver, other.result.receipt, other.result, wrongLock))
        }
        assertFalse(consumeSingle(other))
    }

    @Test fun configuredClickProofDeniesMissingAdmissionLockOrRunEnteredUnderLockBeforeDispatch() {
        val lock = Any()
        val t1 = clickTicket()
        val d1 = Driver(t1)
        val a1 = StrictGenericDirectAttempt(t1, d1, lock)
        assertEquals(Result.NoDispatch, a1.run(cancelled = { false }, fence = normalFence))
        assertEquals(0, d1.clicks)
        assertEquals(0, d1.posts)

        val t2 = clickTicket()
        val d2 = Driver(t2)
        val a2 = StrictGenericDirectAttempt(t2, d2, lock)
        synchronized(lock) {
            assertEquals(Result.NoDispatch, a2.run(cancelled = { false }, fence = normalFence))
        }
        assertEquals(0, d2.prepares)
        assertEquals(0, d2.clicks)
    }

    @Test fun ordinarySettlementRevokedByStopLateCallbackOrDuplicateRun() {
        var stopped = false
        val stop = singleClickRun(cancelled = { stopped })
        synchronized(stop.lock) {
            stopped = true
            assertFalse(consumeSingle(stop))
            stopped = false
            assertFalse(consumeSingle(stop))
        }

        lateinit var late: (AdmissionState) -> AttemptReceipt?
        val invalid = singleClickRun(rememberCommit = { late = it })
        synchronized(invalid.lock) {
            assertNull(late(allowed))
            assertFalse(consumeSingle(invalid))
        }

        val duplicate = singleClickRun()
        assertEquals(Result.AlreadyInvoked, duplicate.attempt.run(cancelled = { false }, fence = normalFence))
        assertFalse(consumeSingle(duplicate))
        assertEquals(1, duplicate.driver.clicks)
    }

    @Test fun selectedOnlyProgressDoesNotAuthenticateCheckedTransition() {
        val run = singleClickRun(checkedTransition = false)
        // Existing generic classification remains unchanged.
        assertEquals(Effect.VERIFIED_PROGRESS, run.result.effect)
        assertFalse(consumeSingle(run))
    }

    @Test fun markerLegacyAndTypeResultsCannotAuthenticateOrdinaryCheckableClick() {
        val (markerDriver, markerAttempt, markerResult) = markerRun()
        val lock = Any()
        synchronized(lock) {
            assertFalse(markerAttempt.consumeVerifiedSingleClickSettlement(
                markerDriver, markerResult.receipt, markerResult, lock))
        }
        // Trying the separate ordinary-click path does not revoke the marker.
        assertTrue(checkNotNull(markerAttempt.consumeVerifiedMarkerSettlement(markerDriver, markerResult))())

        val legacyTicket = clickTicket()
        val legacyDriver = Driver(legacyTicket)
        val legacy = StrictGenericDirectAttempt(legacyTicket, legacyDriver)
        val legacyResult = legacy.run(cancelled = { false }, fence = normalFence) as Result.Admitted
        synchronized(lock) {
            assertFalse(legacy.consumeVerifiedSingleClickSettlement(legacyDriver, legacyResult.receipt, legacyResult, lock))
        }

        val type = typeTicket()
        val typeDriver = Driver(type)
        val typeAttempt = StrictGenericDirectAttempt(type, typeDriver, lock)
        assertEquals(Result.NoDispatch, typeAttempt.run("fixture", { false }, AdmissionFence { commit ->
            synchronized(lock) { commit(allowed) }
        }))
        assertEquals(0, typeDriver.types)
        assertEquals(0, typeDriver.prepares)

        val marker = StrictGenericActionGate.ExpectedClickMarker("fixture-marker", false)
        val markerTicket = checkNotNull(gate.bind(ready(), offered,
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = marker)))
        val scopedMarkerDriver = Driver(markerTicket)
        val scopedMarker = StrictGenericDirectAttempt(markerTicket, scopedMarkerDriver, lock)
        assertEquals(Result.NoDispatch, scopedMarker.run(cancelled = { false }, fence = AdmissionFence { commit ->
            synchronized(lock) { commit(allowed) }
        }))
        assertEquals(0, scopedMarkerDriver.prepares)

        val regularWindow = window.copy(elements = listOf(click.copy(isCheckable = false), input, scroll))
        val regularTicket = clickTicket(regularWindow)
        val regularDriver = Driver(regularTicket)
        val scopedRegular = StrictGenericDirectAttempt(regularTicket, regularDriver, lock)
        assertEquals(Result.NoDispatch, scopedRegular.run(cancelled = { false }, fence = AdmissionFence { commit ->
            synchronized(lock) { commit(allowed) }
        }))
        assertEquals(0, regularDriver.prepares)
    }

    @Test fun earlyWrongConsumeCannotLeaveLaterProofUsable() {
        val foreign = singleClickRun()
        val lock = Any()
        val ticket = clickTicket()
        val driver = Driver(ticket)
        val attempt = StrictGenericDirectAttempt(ticket, driver, lock)
        synchronized(lock) {
            assertFalse(attempt.consumeVerifiedSingleClickSettlement(driver,
                foreign.result.receipt, foreign.result, lock))
        }
        val result = attempt.run(cancelled = { false }, fence = AdmissionFence { commit ->
            synchronized(lock) { commit(allowed) }
        }) as Result.Admitted
        assertEquals(Effect.VERIFIED_PROGRESS, result.effect)
        synchronized(lock) {
            assertFalse(attempt.consumeVerifiedSingleClickSettlement(driver, result.receipt, result, lock))
        }
    }
}
