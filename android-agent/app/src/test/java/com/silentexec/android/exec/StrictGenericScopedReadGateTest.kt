package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictGenericScopedReadGateTest {
    private val active = StrictGenericWindowIdentity("fixture.external", 7, 1)
    private val self = setOf("com.silentexec.android", "com.silentexec.android.debug")
    private val scope = StrictGenericExpectedReadScope(active.packageName)
    private val header = StrictGenericNodeHeader(active.packageName, active.windowId, true, true, false)

    private class Root(var identity: StrictGenericWindowIdentity)

    @Test fun foreignOrSelfRootStopsBeforeWindowLookupAndChildCount() {
        for (identity in listOf(active.copy(packageName = "fixture.other"),
            active.copy(packageName = "com.silentexec.android.debug"), active.copy(windowId = -1),
            active.copy(orientation = 0), active.copy(packageName = ""))) {
            val root = Root(identity)
            val order = mutableListOf<String>()
            val result = StrictGenericScopedReadGate.acquire(scope, self, null,
                root = { order.add("root"); root },
                identity = { order.add("identity"); it.identity },
                activeProof = { _, _ -> order.add("active"); true },
                childCount = { order.add("count"); 1 })
            assertNull(result)
            assertEquals(listOf("root", "identity"), order)
        }
        val hostScope = StrictGenericExpectedReadScope("com.silentexec.android.debug")
        assertFalse(hostScope.accepts(active.copy(packageName = "com.silentexec.android.debug"), self))
    }

    @Test fun exactOrRetainedWindowDeniesDifferentWindowAndOrientationBeforeStructure() {
        val exactScope = StrictGenericExpectedReadScope(active.packageName, active)
        for (identity in listOf(active.copy(windowId = 8), active.copy(orientation = 2))) {
            for ((selectedScope, retained) in listOf(exactScope to null, scope to active)) {
                var activeProofs = 0
                var counts = 0
                val result = StrictGenericScopedReadGate.acquire(selectedScope, self, retained,
                    root = { Root(identity) }, identity = { it.identity },
                    activeProof = { _, _ -> activeProofs++; true },
                    childCount = { counts++; 1 })
                assertNull(result)
                assertEquals(0, activeProofs)
                assertEquals(0, counts)
            }
        }
        assertFalse(StrictGenericExpectedReadScope("fixture.external ", active).accepts(active, self))
        assertFalse(StrictGenericExpectedReadScope(active.packageName,
            active.copy(packageName = "fixture.other")).accepts(active, self))
        assertTrue(exactScope.accepts(active, self))
    }

    @Test fun expectedRootMustPassActiveProofAndIdentityRecheckBeforeCount() {
        val root = Root(active)
        val order = mutableListOf<String>()
        val result = StrictGenericScopedReadGate.acquire(scope, self, null,
            root = { order.add("root"); root }, identity = { order.add("identity"); it.identity },
            activeProof = { candidate, identity ->
                assertSame(root, candidate)
                assertEquals(active, identity)
                order.add("active")
                true
            },
            childCount = { order.add("count"); 2 })
        assertEquals(active, result?.first)
        assertSame(root, result?.second)
        assertEquals(listOf("root", "identity", "active", "identity", "count", "identity", "active", "identity"), order)

        var count = 0
        assertNull(StrictGenericScopedReadGate.acquire(scope, self, null,
            root = { Root(active) }, identity = { it.identity },
            activeProof = { _, _ -> false }, childCount = { count++; 1 }))
        assertEquals(0, count)
        assertNull(StrictGenericScopedReadGate.acquire(scope, self, null,
            root = { Root(active) }, identity = { it.identity },
            activeProof = { candidate, _ -> candidate.identity = active.copy(windowId = 9); true },
            childCount = { count++; 1 }))
        assertEquals(0, count)
    }

    @Test fun metadataOnlyReadUsesNoCountAndFailedPostCountProofDoesNotPublish() {
        val root = Root(active)
        var proofs = 0
        val identityOnly = StrictGenericScopedReadGate.acquire(scope, self, active,
            root = { root }, identity = { it.identity },
            activeProof = { _, _ -> proofs++; true })
        assertSame(root, identityOnly?.second)
        assertEquals(1, proofs)
        var counts = 0
        proofs = 0
        assertNull(StrictGenericScopedReadGate.acquire(scope, self, null,
            root = { root }, identity = { it.identity },
            activeProof = { _, _ -> ++proofs == 1 },
            childCount = { counts++; 1 }))
        assertEquals(1, counts)
        assertEquals(2, proofs)
        assertNull(StrictGenericScopedReadGate.acquire(scope, self, null,
            root = { root }, identity = { it.identity },
            activeProof = { _, _ -> true }, childCount = { 0 }))
    }

    @Test fun foreignPasswordInvisibleAndInactiveNodeCannotEnterContentCallback() {
        var reads = 0
        var headers = 0
        for (candidate in listOf(header.copy(packageName = "fixture.other"), header.copy(windowId = 8),
            header.copy(password = true), header.copy(visible = false), null)) {
            assertNull(StrictGenericScopedReadGate.readNode(scope, self, active,
                current = { active }, header = { headers++; candidate }, requireVisible = true,
                read = { reads++; "not reached" }))
        }
        assertEquals(5, headers)
        assertEquals(0, reads)
        for (current in listOf(null, active.copy(windowId = 8), active.copy(packageName = "fixture.other"))) {
            assertNull(StrictGenericScopedReadGate.readNode(scope, self, active,
                current = { current }, header = { headers++; header }, requireVisible = true,
                read = { reads++; "not reached" }))
        }
        assertEquals(5, headers)
        assertEquals(0, reads)
    }

    @Test fun validNodeReadRequiresCurrentIdentityAndHeaderBeforeAndAfter() {
        val order = mutableListOf<String>()
        val result = StrictGenericScopedReadGate.readNode(scope, self, active,
            current = { order.add("current"); active },
            header = { order.add("header"); header },
            requireVisible = true, read = { order.add("read"); "observed" })
        assertEquals("observed", result)
        assertEquals(listOf("current", "header", "read", "header", "current"), order)
        // Structural access may inspect an invisible same-window non-password
        // node; visible content remains ineligible independently.
        assertEquals(3, StrictGenericScopedReadGate.readNode(scope, self, active,
            current = { active }, header = { header.copy(visible = false) }, read = { 3 }))
    }

    @Test fun detectedContentReadRaceDiscardsValueAndNeverRetries() {
        var live: StrictGenericWindowIdentity? = active
        var node = header
        var reads = 0
        val result = StrictGenericScopedReadGate.readNode(scope, self, active,
            current = { live }, header = { node }, requireVisible = true,
            read = { reads++; live = active.copy(orientation = 2); "not published" })
        assertNull(result)
        assertEquals(1, reads)
        live = active
        assertNull(StrictGenericScopedReadGate.readNode(scope, self, active,
            current = { live }, header = { node }, requireVisible = true,
            read = { reads++; node = header.copy(password = true); "not published" }))
        assertEquals(2, reads)
    }

    @Test fun scopedRootAndNodeGateRejectSelfEvenWhenCallerSelectsIt() {
        val host = active.copy(packageName = "com.silentexec.android")
        val hostScope = StrictGenericExpectedReadScope(host.packageName, host)
        var reads = 0
        assertNull(StrictGenericScopedReadGate.acquire(hostScope, self, null,
            root = { Root(host) }, identity = { it.identity },
            activeProof = { _, _ -> reads++; true }, childCount = { reads++; 1 }))
        assertNull(StrictGenericScopedReadGate.readNode(hostScope, self, host,
            current = { reads++; host }, header = { reads++; header.copy(packageName = host.packageName) },
            requireVisible = true, read = { reads++; "not reached" }))
        assertEquals(0, reads)
    }
}
