package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictGenericPlanningCollectorTest {
    private val active = StrictGenericWindowIdentity("fixture.external", 7, 1)
    private val self = setOf("com.silentexec.android", "com.silentexec.android.debug")
    private val app = StrictGenericWindowEntry(7, application = true, active = true)

    @Test fun windowGateRejectsInactiveSelfAmbiguousNonApplicationAndIdentityMismatch() {
        assertTrue(StrictGenericWindowGate.accepts(active, active, listOf(app), self))
        assertTrue(StrictGenericWindowGate.accepts(active, active,
            listOf(app, StrictGenericWindowEntry(8, application = true, active = false)), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active, listOf(app.copy(active = false)), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active, listOf(app, app.copy(id = 8)), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active, listOf(app.copy(application = false)), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active.copy(windowId = 8), listOf(app), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active.copy(packageName = "other"), listOf(app), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active.copy(orientation = 2), listOf(app), self))
        val host = active.copy(packageName = "com.silentexec.android.debug")
        assertFalse(StrictGenericWindowGate.accepts(host, host, listOf(app), self))
        assertFalse(StrictGenericWindowGate.accepts(active.copy(packageName = ""), active.copy(packageName = ""), listOf(app), self))
        assertFalse(StrictGenericWindowGate.accepts(active, active, listOf(app, app.copy(active = false)), self))
    }

    private class Node(
        var header: StrictGenericNodeHeader = StrictGenericNodeHeader("fixture.external", 7, true, true, false),
        var label: String = "", var editable: Boolean = false, var clickable: Boolean = false,
        val children: MutableList<Node?> = mutableListOf(),
        var resourceId: String = "", var clazz: String? = null, var description: String = "",
        var xOffset: Int = 0, var scrollable: Boolean = false, var forward: Boolean = false
    )

    private class Source(var window: StrictGenericWindowIdentity?) : StrictGenericTreeSource<Node> {
        var reads = 0
        var onRead: ((Node) -> Unit)? = null
        var readHeader: ((Node) -> StrictGenericNodeHeader?)? = null
        val contentReads = mutableListOf<Node>()
        override fun currentWindow() = window
        override fun header(node: Node): StrictGenericNodeHeader? {
            val read = readHeader
            return if (read == null) node.header else read(node)
        }
        override fun childCount(node: Node) = node.children.size
        override fun child(node: Node, index: Int) = node.children[index]
        override fun visibleSnapshot(node: Node, id: Int, parentId: Int): UiNodeSnapshot {
            reads++
            contentReads.add(node)
            onRead?.invoke(node)
            return UiNodeSnapshot(id = id, parentId = parentId, className = node.clazz ?: if (node.editable)
                "android.widget.EditText" else if (node.clickable) "android.widget.Button" else "android.widget.TextView",
                text = node.label, contentDescription = node.description, resourceId = node.resourceId,
                left = id * 20 + node.xOffset, top = id * 40, right = id * 20 + 20 + node.xOffset,
                bottom = id * 40 + 30, isClickable = node.clickable, isEditable = node.editable,
                isScrollable = node.scrollable, canScrollForward = node.forward)
        }
    }

    private fun collect(root: Node, source: Source = Source(active)) =
        StrictGenericPlanningCollector.collect(root, active, source, viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))

    private fun unavailable(result: StrictGenericPlanningResult, reason: StrictGenericPlanningResult.Denial) {
        assertEquals(StrictGenericPlanningResult.Unavailable(reason), result)
    }

    @Test fun safeActiveTreeOffersFrozenSnapshotAndNeverOffersDisabledAction() {
        val first = Node(label = "Catalog", clickable = true)
        val disabled = Node(label = "Disabled", clickable = true)
        disabled.header = disabled.header.copy(enabled = false)
        val root = Node(children = mutableListOf(first, disabled))
        val source = Source(active)
        val ready = collect(root, source) as StrictGenericPlanningResult.Ready
        assertEquals(6, source.reads)
        assertEquals(active.packageName, ready.planningWindow.packageName)
        assertEquals(active.windowId, ready.planningWindow.windowId)
        assertEquals(active.orientation, ready.planningWindow.orientation)
        assertTrue(ready.planningWindow.elements.single { it.label == "Catalog" }.isClickable)
        assertFalse(ready.planningWindow.elements.single { it.label == "Disabled" }.isClickable)
        first.label = "Changed"
        assertTrue(ready.planningWindow.elements.any { it.label == "Catalog" })
        val mutation = runCatching { (ready.planningWindow.elements as MutableList<CompressedUiElement>).clear() }
        assertTrue(mutation.isFailure)
    }

    @Test fun foreignOrPasswordAnywhereDeniesBeforeAnyTextReadIncludingInvisibleNodes() {
        val safe = Node(label = "Catalog", clickable = true)
        for (header in listOf(safe.header.copy(packageName = "foreign"), safe.header.copy(windowId = 9),
            safe.header.copy(password = true), safe.header.copy(password = true, visible = false),
            safe.header.copy(packageName = "foreign", visible = false))) {
            val source = Source(active)
            val root = Node(children = mutableListOf(safe, Node(header, label = "never read")))
            unavailable(collect(root, source), StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
            assertEquals(0, source.reads)
        }
    }

    @Test fun missingChildDepthAndOversizeStructureDenyWithoutAnyText() {
        val source = Source(active)
        unavailable(collect(Node(children = mutableListOf(null)), source), StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        assertEquals(0, source.reads)
        val root = Node()
        var tail = root
        repeat(IndexedTreeLimits.MAX_DEPTH + 1) {
            val child = Node()
            tail.children.add(child)
            tail = child
        }
        unavailable(collect(root, source), StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        val tooLarge = Node(children = MutableList<Node?>(IndexedTreeLimits.MAX_NODES) { Node() })
        unavailable(collect(tooLarge, source), StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        assertEquals(0, source.reads)
    }

    @Test fun sensitiveLexicalContentBeyondCompressedOfferAndAcrossVisibleNodesIsDenied() {
        val many = MutableList<Node?>(TreeCompressor.MAX_AGENT_ELEMENTS + 5) { Node(label = "Entry $it", clickable = true) }
        many.add(Node(label = "checkout"))
        unavailable(collect(Node(children = many)), StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        unavailable(collect(Node(children = mutableListOf(Node(label = "Pay"), Node(label = "now")))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        unavailable(collect(Node(children = mutableListOf(Node(label = "كلمة المرور", editable = true)))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        unavailable(collect(Node(children = mutableListOf(Node(label = "Password", editable = true)))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
    }

    @Test fun machineIdentifierFallbackCannotExposeSensitiveBlankLabel() {
        for (id in listOf("fixture:id/checkoutButton", "fixture:id/pay_now", "fixture:id/cardNumber",
            "fixture:id/CONFIRM_PAYMENT", "fixture:id/confirmPayment", "fixture:id/CARD_NUMBER", "fixture:id/pay-now")) {
            unavailable(collect(Node(children = mutableListOf(Node(clickable = true, resourceId = id)))),
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        }
        unavailable(collect(Node(children = mutableListOf(Node(clickable = true, clazz = "fixture.ConfirmPaymentButton")))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        unavailable(collect(Node(children = mutableListOf(Node(editable = true, resourceId = "fixture:id/PasswordField")))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        unavailable(collect(Node(children = mutableListOf(Node(editable = true, label = "كلمة", description = "المرور")))),
            StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        val safe = collect(Node(children = mutableListOf(Node(clickable = true, resourceId = "fixture:id/catalogButton"))))
        assertTrue(safe is StrictGenericPlanningResult.Ready)
    }

    @Test fun refreshedHeaderUnavailableOrChangedRejectsBeforeReadingThatNode() {
        val button = Node(label = "Never read", clickable = true)
        val root = Node(children = mutableListOf(button))
        val first = Source(active)
        first.readHeader = { if (it === button) null else it.header }
        unavailable(collect(root, first), StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        assertEquals(0, first.reads)

        for (newHeader in listOf(null, button.header.copy(password = true), button.header.copy(windowId = 9))) {
            val source = Source(active)
            var readsOfButtonHeader = 0
            source.readHeader = {
                if (it === button && ++readsOfButtonHeader > 1) newHeader else it.header
            }
            unavailable(collect(root, source), StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            assertFalse(source.contentReads.contains(button))
        }
    }

    @Test fun monotonicBudgetRejectsImmediatelyAfterSlowRefreshWithoutContentRead() {
        var now = 0L
        val button = Node(label = "Never read", clickable = true)
        val root = Node(children = mutableListOf(button))
        val source = Source(active)
        var headerCalls = 0
        source.readHeader = {
            headerCalls++
            if (it === button) now = 2_500_000_000L
            it.header
        }
        unavailable(StrictGenericPlanningCollector.collect(root, active, source,
            viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { now }, startedNanos = 0L)),
            StrictGenericPlanningResult.Denial.TIME_BUDGET)
        assertEquals(2, headerCalls)
        assertEquals(0, source.reads)
    }

    @Test fun identicalHeaderWithChangedFinalVisibleTextDescriptionRoleGeometryOrIdentityIsRejected() {
        val changes: List<(Node) -> Unit> = listOf(
            { it.label = "pay now" },
            { it.description = "checkout" },
            { it.clickable = false },
            { it.editable = true },
            { it.xOffset = 11 },
            { it.resourceId = "fixture:id/card_number" },
            { it.clazz = "fixture.ConfirmPaymentButton" },
            { it.scrollable = true; it.forward = true }
        )
        for (change in changes) {
            val button = Node(label = "Catalog", clickable = true, resourceId = "fixture:id/catalog")
            val root = Node(children = mutableListOf(button))
            val source = Source(active)
            var buttonReads = 0
            source.onRead = { if (it === button && ++buttonReads == 2) change(button) }
            unavailable(collect(root, source), StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            assertEquals(2, buttonReads)
        }
    }

    @Test fun sharedBudgetStopsNextAcquisitionEvenWhenSlowRemoteCallThrows() {
        var now = 0L
        var calls = 0
        val time = StrictGenericObservationBudget(nowNanos = { now }, startedNanos = 0L)
        val failure = runCatching {
            time.call {
                calls++
                now = 2_500_000_000L
                error("Synthetic remote failure")
            }
        }.exceptionOrNull()
        assertTrue(failure is StrictGenericObservationBudget.Exceeded)
        val next = runCatching { time.call { calls++ } }.exceptionOrNull()
        assertTrue(next is StrictGenericObservationBudget.Exceeded)
        assertEquals(1, calls)
    }

    @Test fun oversizedTextIsRejectedNotTruncatedAndWindowOrChildReplacementNeverSurfacesSnapshot() {
        unavailable(collect(Node(children = mutableListOf(Node(label = "x".repeat(5000) + " checkout")))),
            StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        val oversized = Node(children = MutableList<Node?>(40) { Node(label = "x".repeat(4096)) })
        unavailable(collect(oversized), StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        val button = Node(label = "Catalog", clickable = true)
        val root = Node(children = mutableListOf(button))
        val changedWindow = Source(active)
        changedWindow.onRead = { changedWindow.window = active.copy(windowId = 9) }
        unavailable(collect(root, changedWindow), StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
        val changedChild = Source(active)
        changedChild.onRead = { if (it === root) root.children[0] = Node(label = "Replacement", clickable = true) }
        unavailable(collect(root, changedChild), StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
    }
}
