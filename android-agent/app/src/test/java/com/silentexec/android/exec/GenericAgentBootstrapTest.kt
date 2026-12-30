package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class GenericAgentBootstrapTest {
    private val host = "com.silentexec.android.debug"
    private val identity = LocalLauncherIdentity("com.example.moonlight", "com.example.moonlight.Workbench")
    private val second = LocalLauncherIdentity("com.example.moonlight", "com.example.moonlight.Other")
    private val goal = "In Moonlight Desk, enable focus mode and check its status."
    private fun request(allowed: Boolean = true) = GenericBootstrapRequest(goal, true, true,
        true, true, true, allowed)

    private fun row(id: LocalLauncherIdentity = identity, label: String = "Moonlight Desk") =
        LocalLauncherCandidate(id.packageName, id.activityName, label, launcher = true, currentProfile = true,
            applicationEnabled = true, activityEnabled = true, exported = true, suspended = false,
            requiresPermission = false)

    private fun selection(): GenericBootstrapSelection {
        val req = request()
        val catalog = checkNotNull(GenericBootstrapCatalog.create(req, host, true, listOf(row())))
        return checkNotNull(catalog.select(catalog.targets.single().id, req, true, true))
    }
    private fun stamp(id: LocalLauncherIdentity = identity, label: String = "Moonlight Desk") =
        LocalLauncherReviewStamp(id, label, 1234, 1, 100L, 101L, "a".repeat(64))

    @Test fun pickerIsLocalExplicitBoundedAndSupportsAmbiguousNamesWithoutGuessing() {
        val req = request()
        val catalog = checkNotNull(GenericBootstrapCatalog.create(req, host, true,
            listOf(row(), row(second), row(LocalLauncherIdentity(host, "$host.Main")),
                row(LocalLauncherIdentity("com.example.blocked", "com.example.blocked.Main")).copy(exported = false))))
        assertEquals(setOf(identity, second), catalog.targets.map { it.identity }.toSet())
        assertEquals(2, catalog.targets.size)
        assertEquals(setOf("Moonlight Desk"), catalog.targets.map { it.displayedLabel }.toSet())
        val chosen = catalog.targets.single { it.identity == second }
        assertEquals(second, catalog.select(chosen.id, req, true, true)?.target?.identity)
        assertNull(catalog.select(chosen.id, req, true, true))
        assertNull(GenericBootstrapCatalog.create(req, host, true, listOf(row(), row().copy(exported = false))))
        assertNull(GenericBootstrapCatalog.create(req, host, false, listOf(row())))
        assertNull(GenericBootstrapCatalog.create(request(false), host, true, listOf(row())))
    }

    @Test fun missingHumanChoiceAndStaleScopeConsumeCatalog() {
        val req = request()
        val denied = checkNotNull(GenericBootstrapCatalog.create(req, host, true, listOf(row())))
        assertNull(denied.select(1, req, true, false))
        assertNull(denied.select(1, req, true, true))
        val stale = checkNotNull(GenericBootstrapCatalog.create(req, host, true, listOf(row())))
        assertNull(stale.select(1, request(), true, true))
        assertNull(stale.select(1, req, true, true))
        val cancelled = checkNotNull(GenericBootstrapCatalog.create(req, host, true, listOf(row())))
        cancelled.cancel()
        assertNull(cancelled.select(1, req, true, true))
    }

    @Test fun wrongComponentAndReviewStampNeverCallPlatformAndCannotBeRetried() {
        val chosen = selection()
        val driver = Driver()
        val result = GenericAgentBootstrap(chosen, stamp(second), host).run(driver,
            claimAdmission = { _, _ -> error("wrong stamp cannot admit") },
            cancelled = { false }, observeStrict = { error("wrong stamp cannot observe") })
        assertEquals(GenericAgentBootstrap.Result.RejectedBeforeDispatch, result)
        assertEquals(0, driver.calls)
        assertEquals(GenericAgentBootstrap.Result.ReviewRequired,
            GenericAgentBootstrap(chosen, stamp(), host).run(driver, { _, _ -> true }, { false }) {
                error("consumed proposal")
            })
        assertEquals(0, driver.calls)
    }

    @Test fun verifiedPackageIsNotTaskSuccessAndWrongStrictFrameIsReviewOnly() {
        val driver = Driver()
        var claims = 0
        var observed = 0
        val result = GenericAgentBootstrap(selection(), stamp(), host).run(driver,
            claimAdmission = { approved, original ->
                assertEquals(stamp(), approved)
                assertEquals(goal, original)
                claims++
                true
            },
            cancelled = { false }, observeStrict = {
                assertEquals(1, driver.launches)
                observed++
                StrictGenericPlanningResult.Unavailable(StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
            })
        assertEquals(1, claims)
        assertEquals(1, observed)
        assertEquals(1, driver.launches)
        assertEquals(GenericAgentBootstrap.Result.ReviewRequired, result)
    }

    @Test fun stopOrForegroundMismatchNeverCallsStrictObservation() {
        val stopped = Driver()
        assertEquals(GenericAgentBootstrap.Result.RejectedBeforeDispatch,
            GenericAgentBootstrap(selection(), stamp(), host).run(stopped, { _, _ -> true }, { true }) {
                error("stop before dispatch must not observe")
            })
        assertEquals(0, stopped.calls)
        val switched = Driver(foreground = "com.example.other")
        assertEquals(GenericAgentBootstrap.Result.ReviewRequired,
            GenericAgentBootstrap(selection(), stamp(), host).run(switched, { _, _ -> true }, { false }) {
                error("wrong foreground must not be observed")
            })
        assertEquals(1, switched.launches)
    }

    @Test fun localCatalogDoesNotQueryWithoutAdmissionAndRevalidatesExactRow() {
        var count = 0
        var scope: String? = "none"
        var currentLabel = "Moonlight Desk"
        val lookup = LocalLauncherLookup(host) { pkg ->
            count++
            scope = pkg
            listOf(LocalLauncherMetadata(identity.packageName, identity.activityName, currentLabel,
                sameProfile = true, crossProfileForwarder = false, installed = true, instantApp = false,
                verifiedLauncherFilter = true, applicationEnabled = true, activityEnabled = true,
                exported = true, suspended = false, requiresPermission = false))
        }
        assertNull(lookup.genericCatalog(request(false)))
        assertEquals(0, count)
        val req = request()
        val catalog = checkNotNull(lookup.genericCatalog(req))
        assertEquals(1, count)
        assertNull(scope)
        val chosen = checkNotNull(catalog.select(1, req, true, true))
        assertTrue(lookup.stillEligibleGenericSelectedComponent(chosen))
        assertEquals(identity.packageName, scope)
        currentLabel = "Changed"
        assertFalse(lookup.stillEligibleGenericSelectedComponent(chosen))
    }

    private inner class Driver(private val foreground: String = "com.example.moonlight") :
        ExplicitAppLaunchDispatch.Driver {
        var calls = 0
        var launches = 0
        override fun stillEligible(identity: LocalLauncherIdentity): Boolean {
            calls++
            return identity == this@GenericAgentBootstrapTest.identity
        }
        override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean {
            calls++
            if (!admit()) return false
            launches++
            return true
        }
        override fun observeForeground(): String { calls++; return foreground }
    }
}
