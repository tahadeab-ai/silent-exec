package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class ExplicitAppLaunchDispatchTest {
    private val identity = LocalLauncherIdentity("com.example.notes", "com.example.notes.MainActivity")
    private val host = "com.silentexec.android.debug"

    private class FixtureDriver(
        var eligible: Boolean = true,
        var foreground: String? = "com.example.notes"
    ) : ExplicitAppLaunchDispatch.Driver {
        val calls = mutableListOf<String>()
        var starts = 0
        var eligibilityFailure = false
        var observationFailure = false
        var dispatch: ((() -> Boolean) -> Boolean)? = null

        override fun stillEligible(identity: LocalLauncherIdentity): Boolean {
            calls.add("eligible")
            if (eligibilityFailure) throw SecurityException("synthetic")
            return eligible
        }

        override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean {
            calls.add("dispatch")
            return dispatch?.invoke(admit) ?: issue(admit)
        }

        fun issue(admit: () -> Boolean): Boolean {
            if (!admit()) return false
            starts++
            return true
        }

        override fun observeForeground(): String? {
            calls.add("observe")
            if (observationFailure) throw IllegalStateException("synthetic")
            return foreground
        }
    }

    private fun instance() = ExplicitAppLaunchDispatch(identity, host)

    @Test fun exactIdentityAdmissionSingleStartAndIndependentVisibility() {
        val calls = mutableListOf<String>()
        var starts = 0
        val driver = object : ExplicitAppLaunchDispatch.Driver {
            override fun stillEligible(selected: LocalLauncherIdentity): Boolean {
                assertEquals(identity, selected)
                calls.add("eligible")
                return true
            }
            override fun dispatchExact(selected: LocalLauncherIdentity, admit: () -> Boolean): Boolean {
                assertEquals(identity, selected)
                calls.add("resolve-exact")
                if (!admit()) return false
                calls.add("start")
                starts++
                return true
            }
            override fun observeForeground(): String {
                calls.add("observe")
                return identity.packageName
            }
        }
        val run = instance()
        val outcome = run.run(driver, claimAdmission = {
            assertEquals(identity, it)
            calls.add("claim")
            true
        }, cancelled = { false })
        assertEquals(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE, outcome)
        assertEquals(listOf("eligible", "resolve-exact", "claim", "start", "observe"), calls)
        assertEquals(1, starts)
        assertEquals(ExplicitAppLaunchDispatch.Outcome.ALREADY_USED,
            run.run(driver, { error("No repeated claim") }, { false }))
        assertEquals(1, starts)
    }

    @Test fun malformedSelfStaleMissingOrPermissionFailureCannotStart() {
        for (selected in listOf(
            identity.copy(packageName = "bad/package"),
            identity.copy(activityName = "bad/class"),
            LocalLauncherIdentity(host, "$host.MainActivity"),
            LocalLauncherIdentity("com.silentexec.android", "com.silentexec.android.MainActivity")
        )) {
            val driver = FixtureDriver()
            assertEquals(ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
                ExplicitAppLaunchDispatch(selected, host).run(driver, { error("No claim") }, { false }))
            assertTrue(driver.calls.isEmpty())
        }
        for (driver in listOf(FixtureDriver(eligible = false), FixtureDriver().apply { eligibilityFailure = true })) {
            assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
                instance().run(driver, { error("No claim") }, { false }))
            assertEquals(listOf("eligible"), driver.calls)
            assertEquals(0, driver.starts)
        }
        val missingAtFinalResolution = FixtureDriver().apply { dispatch = { false } }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            instance().run(missingAtFinalResolution, { error("No claim after missing exact component") }, { false }))
        assertEquals(0, missingAtFinalResolution.starts)
        assertEquals(listOf("eligible", "dispatch"), missingAtFinalResolution.calls)
        val permissionChangedAtResolution = FixtureDriver().apply {
            dispatch = { throw SecurityException("synthetic") }
        }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            instance().run(permissionChangedAtResolution, { error("No claim after resolution exception") }, { false }))
        assertEquals(0, permissionChangedAtResolution.starts)
    }

    @Test fun cancellationBeforeEligibilityOrAtFinalFenceCannotStart() {
        val early = FixtureDriver()
        assertEquals(ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            instance().run(early, { error("No claim") }, { true }))
        assertTrue(early.calls.isEmpty())
        var stopped = false
        val late = FixtureDriver()
        late.dispatch = { admit -> stopped = true; late.issue(admit) }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            instance().run(late, { error("Stop won before final fence") }, { stopped }))
        assertEquals(0, late.starts)
        val refused = FixtureDriver()
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            instance().run(refused, { false }, { false }))
        assertEquals(0, refused.starts)
        assertFalse(refused.calls.contains("observe"))
    }

    @Test fun admittedFalseOrThrowRemainsUncertainAndNeverRetries() {
        for (throwAfterStart in listOf(false, true)) {
            val driver = FixtureDriver()
            driver.dispatch = { admit ->
                check(driver.issue(admit))
                if (throwAfterStart) throw IllegalStateException("synthetic")
                false
            }
            val run = instance()
            assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
                run.run(driver, { true }, { false }))
            assertEquals(1, driver.starts)
            assertFalse(driver.calls.contains("observe"))
            assertEquals(ExplicitAppLaunchDispatch.Outcome.ALREADY_USED, run.run(driver, { false }, { false }))
            assertEquals(1, driver.starts)
        }
        val unknownClaim = FixtureDriver()
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            instance().run(unknownClaim, { throw IllegalStateException("synthetic") }, { false }))
        assertEquals(0, unknownClaim.starts)
        assertFalse(unknownClaim.calls.contains("observe"))
    }

    @Test fun afterAcceptedStartCancellationOrWrongForegroundCannotClaimVisibility() {
        var stopped = false
        val cancelled = FixtureDriver()
        cancelled.dispatch = { admit -> cancelled.issue(admit).also { stopped = true } }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED,
            instance().run(cancelled, { true }, { stopped }))
        assertEquals(1, cancelled.starts)
        assertFalse(cancelled.calls.contains("observe"))
        for (driver in listOf(
            FixtureDriver(foreground = null), FixtureDriver(foreground = "com.example.notes.other"),
            FixtureDriver(foreground = "com.Example.notes"), FixtureDriver().apply { observationFailure = true }
        )) {
            assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED,
                instance().run(driver, { true }, { false }))
            assertEquals(1, driver.starts)
            assertEquals(1, driver.calls.count { it == "observe" })
        }
        var stoppedDuringObservation = false
        val lateStop = object : ExplicitAppLaunchDispatch.Driver {
            override fun stillEligible(identity: LocalLauncherIdentity) = true
            override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean) = admit()
            override fun observeForeground(): String {
                stoppedDuringObservation = true
                return identity.packageName
            }
        }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED,
            instance().run(lateStop, { true }, { stoppedDuringObservation }))
    }

    @Test fun driverProtocolViolationOrRetainedCallbackCannotCreateSecondAdmission() {
        val skipped = FixtureDriver().apply { dispatch = { true } }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            instance().run(skipped, { error("No claim called") }, { false }))
        assertFalse(skipped.calls.contains("observe"))

        val repeated = FixtureDriver()
        var claims = 0
        repeated.dispatch = { admit ->
            check(repeated.issue(admit))
            assertFalse(admit())
            true
        }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            instance().run(repeated, { claims++; true }, { false }))
        assertEquals(1, claims)
        assertEquals(1, repeated.starts)

        var retained: (() -> Boolean)? = null
        val late = FixtureDriver().apply { dispatch = { admit -> retained = admit; false } }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            instance().run(late, { error("No late claim") }, { false }))
        assertFalse(checkNotNull(retained).invoke())
        assertEquals(0, late.starts)
    }
    @Test fun wrongThreadFinalCallbackIsRejectedAndClassifiedUncertain() {
        val driver = FixtureDriver()
        val callbackResult = AtomicReference<Boolean?>()
        var claims = 0
        driver.dispatch = { admit ->
            val worker = Thread { callbackResult.set(admit()) }
            worker.start()
            worker.join()
            false
        }
        val run = instance()
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            run.run(driver, { claims++; true }, { false }))
        assertEquals(false, callbackResult.get())
        assertEquals(0, claims)
        assertEquals(0, driver.starts)
        assertFalse(driver.calls.contains("observe"))
        assertEquals(ExplicitAppLaunchDispatch.Outcome.ALREADY_USED,
            run.run(driver, { error("No repeated claim") }, { false }))
    }
}
