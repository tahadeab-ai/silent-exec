package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import com.silentexec.android.exec.StrictGenericPlanningResult.Denial
import com.silentexec.android.exec.StrictGenericPlanningResult.FailureStage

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
        var xOffset: Int = 0, var yOffset: Int = 0, var scrollable: Boolean = false, var forward: Boolean = false
    )

    private class Source(var window: StrictGenericWindowIdentity?) : StrictGenericTreeSource<Node> {
        var reads = 0
        var onRead: ((Node) -> Unit)? = null
        var readHeader: ((Node) -> StrictGenericNodeHeader?)? = null
        var readWindow: (() -> StrictGenericWindowIdentity?)? = null
        var readCount: ((Node) -> Int)? = null
        var transformSnapshot: ((Node, UiNodeSnapshot) -> UiNodeSnapshot?)? = null
        val contentReads = mutableListOf<Node>()
        override fun currentWindow(): StrictGenericWindowIdentity? {
            val read = readWindow
            return if (read == null) window else read()
        }
        override fun header(node: Node): StrictGenericNodeHeader? {
            val read = readHeader
            return if (read == null) node.header else read(node)
        }
        override fun childCount(node: Node) = readCount?.invoke(node) ?: node.children.size
        override fun child(node: Node, index: Int) = node.children[index]
        override fun visibleSnapshot(node: Node, id: Int, parentId: Int): UiNodeSnapshot? {
            reads++
            contentReads.add(node)
            onRead?.invoke(node)
            val snapshot = UiNodeSnapshot(id = id, parentId = parentId, className = node.clazz ?: if (node.editable)
                "android.widget.EditText" else if (node.clickable) "android.widget.Button" else "android.widget.TextView",
                text = node.label, contentDescription = node.description, resourceId = node.resourceId,
                left = id * 20 + node.xOffset, top = id * 40 + node.yOffset, right = id * 20 + 20 + node.xOffset,
                bottom = id * 40 + 30 + node.yOffset, isClickable = node.clickable, isEditable = node.editable,
                isScrollable = node.scrollable, canScrollForward = node.forward)
            val transform = transformSnapshot
            return if (transform == null) snapshot else transform(node, snapshot)
        }
    }

    private fun collect(root: Node, source: Source = Source(active)) =
        StrictGenericPlanningCollector.collect(root, active, source, viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))

    private fun unavailable(result: StrictGenericPlanningResult, reason: Denial, stage: FailureStage? = null) {
        assertTrue(result is StrictGenericPlanningResult.Unavailable)
        val denied = result as StrictGenericPlanningResult.Unavailable
        assertEquals(reason, denied.reason)
        if (stage != null) assertEquals(stage, denied.stage)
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
            unavailable(collect(root, source), if (newHeader == null) Denial.WINDOW_CHANGED else Denial.UNSAFE_CONTENT,
                FailureStage.CONTENT_HEADER)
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
            unavailable(collect(root, source), Denial.WINDOW_CHANGED, FailureStage.FINAL_VISIBLE_DATA)
            assertEquals(2, buttonReads)
        }
    }

    @Test fun allRefreshedHeaderStagesDistinguishUnsafeFromOrdinaryChange() {
        val stages = mapOf(
            2 to FailureStage.CONTENT_HEADER, 3 to FailureStage.CONTENT_POST_READ_HEADER,
            4 to FailureStage.FINAL_HEADER, 5 to FailureStage.FINAL_VISIBLE_REFRESH,
            6 to FailureStage.FINAL_POST_READ_HEADER
        )
        for ((read, stage) in stages) {
            val button = Node(label = "Catalog", clickable = true)
            val root = Node(children = mutableListOf(button))
            val variants = listOf(null, button.header.copy(enabled = false), button.header.copy(password = true),
                button.header.copy(packageName = "foreign"), button.header.copy(windowId = 9))
            for ((index, replacement) in variants.withIndex()) {
                val source = Source(active)
                var headerReads = 0
                source.readHeader = {
                    if (it === button && ++headerReads == read) replacement else it.header
                }
                unavailable(collect(root, source), if (index < 2) Denial.WINDOW_CHANGED else Denial.UNSAFE_CONTENT, stage)
            }
        }
    }

    @Test fun activeWindowAndChildCountDenialsIdentifyExactStage() {
        val root = Node(children = mutableListOf(Node(label = "Catalog", clickable = true)))
        for ((index, stage) in mapOf(2 to FailureStage.ACTIVE_AFTER_STRUCTURE,
                3 to FailureStage.ACTIVE_BEFORE_GUARD, 4 to FailureStage.ACTIVE_BEFORE_RETURN)) {
            val source = Source(active)
            var windowReads = 0
            source.readWindow = { if (++windowReads == index) active.copy(windowId = 9) else active }
            unavailable(collect(root, source), Denial.WINDOW_CHANGED, stage)
        }
        for ((index, stage) in mapOf(2 to FailureStage.CONTENT_COUNT, 3 to FailureStage.FINAL_COUNT)) {
            val source = Source(active)
            var rootReads = 0
            source.readCount = { if (it === root && ++rootReads == index) 2 else it.children.size }
            unavailable(collect(root, source), Denial.WINDOW_CHANGED, stage)
        }
    }

    @Test fun snapshotDenialsDistinguishInitialDataAndMissingFinalData() {
        val button = Node(label = "Catalog", clickable = true)
        val root = Node(children = mutableListOf(button))
        val wrongId = Source(active)
        wrongId.transformSnapshot = { node, snapshot -> if (node === button) snapshot.copy(id = 999) else snapshot }
        unavailable(collect(root, wrongId), Denial.WINDOW_CHANGED, FailureStage.CONTENT_DATA)

        val missing = Source(active)
        var reads = 0
        missing.transformSnapshot = { node, snapshot -> if (node === button && ++reads == 2) null else snapshot }
        unavailable(collect(root, missing), Denial.WINDOW_CHANGED, FailureStage.FINAL_VISIBLE_MISSING)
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
        unavailable(collect(root, changedWindow), Denial.WINDOW_CHANGED, FailureStage.ACTIVE_BEFORE_GUARD)
        val changedChild = Source(active)
        changedChild.onRead = { if (it === root) root.children[0] = Node(label = "Replacement", clickable = true) }
        unavailable(collect(root, changedChild), Denial.WINDOW_CHANGED, FailureStage.FINAL_CHILD_ID)
    }
    @Test fun detailedBindingsPreserveEveryPreDedupPeerAndExactRawIdentity() {
        val catalog = Node(label = "Catalog", clickable = true, resourceId = "fixture:id/catalog",
            clazz = "fixture.CustomButton")
        // Same label, exact class/resource/flags/bounds at a different actual
        // node/path. The second peer vanishes in legacy dedup, but must remain
        // visible to the local uniqueness decision.
        val peer = Node(label = "Catalog", clickable = true, resourceId = "fixture:id/catalog",
            clazz = "fixture.CustomButton", xOffset = -20, yOffset = -40)
        val foldedChild = Node(label = "Detail")
        val folded = Node(label = "Open", clickable = true, resourceId = "fixture:id/open",
            children = mutableListOf(foldedChild))
        val disabled = Node(label = "Disabled", clickable = true)
        disabled.header = disabled.header.copy(enabled = false)
        val root = Node(children = mutableListOf(catalog, peer, folded, disabled))
        val plain = collect(root) as StrictGenericPlanningResult.Ready
        val detailed = StrictGenericPlanningCollector.collectDetailed(root, active, Source(active), viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L)) as StrictGenericDetailedResult.Ready<Node>
        assertEquals(plain.planningWindow, detailed.planningWindow)
        val duplicates = detailed.preDedupBindings.filter { it.foldedLabel == "Catalog" }
        assertEquals(2, duplicates.size)
        assertTrue(duplicates[0].handle === catalog && duplicates[1].handle === peer)
        assertEquals(listOf(0), duplicates[0].childPath)
        assertEquals(listOf(1), duplicates[1].childPath)
        assertEquals("fixture.CustomButton", duplicates[0].rawSnapshot.className)
        assertEquals("fixture:id/catalog", duplicates[0].rawSnapshot.resourceId)
        assertEquals(duplicates[0].rawSnapshot.copy(id = duplicates[1].sourceId), duplicates[1].rawSnapshot)
        assertEquals(1, detailed.planningWindow.elements.count { it.label == "Catalog" })
        val offeredCatalog = detailed.planningWindow.elements.single { it.label == "Catalog" }
        assertEquals(duplicates[0].sourceId, detailed.offeredSourceIds[offeredCatalog.index])
        assertFalse(detailed.offeredSourceIds.values.contains(duplicates[1].sourceId))
        val foldedBinding = detailed.preDedupBindings.single { it.handle === folded }
        assertEquals("Open | Detail", foldedBinding.foldedLabel)
        assertEquals("Open", foldedBinding.rawSnapshot.text)
        assertEquals(listOf(2), foldedBinding.childPath)
        assertFalse(detailed.preDedupBindings.any { it.handle === foldedChild })
        val disabledBinding = detailed.preDedupBindings.single { it.handle === disabled }
        assertTrue(disabledBinding.rawSnapshot.isClickable)
        assertFalse(disabledBinding.header.enabled)
        assertFalse(disabledBinding.candidate.isClickable)
        assertFalse(detailed.toString().contains("Catalog"))
        assertFalse(duplicates.first().toString().contains("Catalog"))
        assertTrue(runCatching { (duplicates.first().childPath as MutableList<Int>).clear() }.isFailure)
        assertTrue(runCatching { (detailed.preDedupBindings as MutableList<StrictGenericRawBinding<Node>>).clear() }.isFailure)
        assertTrue(runCatching { (detailed.offeredSourceIds as MutableMap<Int, Int>).clear() }.isFailure)
    }

    @Test fun detailedInventoryRetainsDisabledBlankResourceControlsAndAllVisibleNodesBeforeCompression() {
        val field = Node(editable = true, resourceId = "fixture:id/search_text")
        field.header = field.header.copy(enabled = false)
        val trigger = Node(clickable = true, resourceId = "fixture:id/search_button")
        trigger.header = trigger.header.copy(enabled = false)
        val blank = Node(resourceId = "fixture:id/container")
        val invisible = Node(resourceId = "fixture:id/hidden")
        invisible.header = invisible.header.copy(visible = false)
        val catalog = Node(label = "Catalog", clickable = true)
        val root = Node(children = mutableListOf(field, trigger, blank, invisible, catalog))
        val plain = collect(root) as StrictGenericPlanningResult.Ready
        val detailed = StrictGenericPlanningCollector.collectDetailed(root, active, Source(active), viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L)) as StrictGenericDetailedResult.Ready<Node>
        assertEquals(plain.planningWindow, detailed.planningWindow)
        val fieldEntry = detailed.visibleRecognitionInventory.single { it.rawSnapshot.resourceId == field.resourceId }
        val triggerEntry = detailed.visibleRecognitionInventory.single { it.rawSnapshot.resourceId == trigger.resourceId }
        assertEquals(listOf(1, 2, 3, 4, 6), detailed.visibleRecognitionInventory.map { it.sourceId })
        assertEquals(fieldEntry.sourceId, fieldEntry.rawSnapshot.id)
        assertTrue(fieldEntry.rawSnapshot.isEditable)
        assertFalse(fieldEntry.header.enabled)
        assertTrue(triggerEntry.rawSnapshot.isClickable)
        assertFalse(triggerEntry.header.enabled)
        assertTrue(fieldEntry.rawSnapshot.text.isEmpty() && triggerEntry.rawSnapshot.text.isEmpty())
        for (entry in listOf(fieldEntry, triggerEntry)) {
            assertFalse(detailed.preDedupBindings.any { it.sourceId == entry.sourceId })
            assertFalse(detailed.offeredSourceIds.containsValue(entry.sourceId))
            assertFalse(entry.toString().contains("search"))
        }
        assertTrue(detailed.visibleRecognitionInventory.any { it.rawSnapshot.resourceId == blank.resourceId })
        assertFalse(detailed.visibleRecognitionInventory.any { it.rawSnapshot.resourceId == invisible.resourceId })
        assertTrue(runCatching {
            (detailed.visibleRecognitionInventory as MutableList<StrictGenericVisibleRecognitionNode>).clear()
        }.isFailure)

        // An omitted raw control changing during the final full read still
        // invalidates the entire detailed observation.
        val source = Source(active)
        var reads = 0
        source.onRead = { if (it === field && ++reads == 2) field.resourceId = "fixture:id/search_other" }
        val changed = StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))
        assertTrue(changed is StrictGenericDetailedResult.Unavailable)
        assertEquals(FailureStage.FINAL_VISIBLE_DATA, (changed as StrictGenericDetailedResult.Unavailable).result.stage)
    }

    @Test fun detailedObservationDoesNotReturnBindingsForUnsafeOrChangedTree() {
        val unsafe = Node(label = "Secret", clickable = true)
        unsafe.header = unsafe.header.copy(password = true)
        val denied = StrictGenericPlanningCollector.collectDetailed(Node(children = mutableListOf(unsafe)), active,
            Source(active), viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))
        assertTrue(denied is StrictGenericDetailedResult.Unavailable)
        assertEquals(Denial.UNSAFE_CONTENT, (denied as StrictGenericDetailedResult.Unavailable).result.reason)

        val visible = Node(label = "Catalog", clickable = true)
        val root = Node(children = mutableListOf(visible))
        val source = Source(active)
        var reads = 0
        source.onRead = { if (it === visible && ++reads == 2) visible.label = "Changed" }
        val changed = StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L))
        assertTrue(changed is StrictGenericDetailedResult.Unavailable)
        assertEquals(FailureStage.FINAL_VISIBLE_DATA, (changed as StrictGenericDetailedResult.Unavailable).result.stage)
    }


    @Test fun externalBudgetOnlyTightensDeadlineAndDeniesAfterReadWithoutRawResult() {
        var stopped = false
        var checks = 0
        val budget = StrictGenericObservationBudget(nowNanos = { 0L }, startedNanos = 0L, externalCheck = {
            checks++
            if (stopped) error("Synthetic external deadline")
        })
        val button = Node(label = "Catalog", clickable = true)
        val root = Node(children = mutableListOf(button))
        val source = Source(active)
        source.readHeader = {
            if (it === button) stopped = true
            it.header
        }
        val result = StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800, time = budget)
        assertTrue(result is StrictGenericDetailedResult.Unavailable)
        assertEquals(Denial.TIME_BUDGET, (result as StrictGenericDetailedResult.Unavailable).result.reason)
        assertEquals(0, source.reads)
        assertTrue(checks > 1)

        var reads = 0
        val alreadyExpired = StrictGenericObservationBudget(nowNanos = { 2_500_000_000L }, startedNanos = 0L,
            externalCheck = { /* caller allows work, but own deadline has expired */ })
        assertTrue(runCatching { alreadyExpired.call { reads++ } }.exceptionOrNull() is StrictGenericObservationBudget.Exceeded)
        assertEquals(0, reads)
    }


    @Test fun explicitGeometryQualificationRequiresCompleteSafeFinalFrame() {
        fun sample(changeSecond: (Node) -> Unit = {}, unsafeOriginal: Boolean = false): StrictGenericPlanningResult.Unavailable {
            val search = Node(label = "Search", clickable = true)
            val second = Node(label = if (unsafeOriginal) "Password" else "Catalog")
            val editable = Node(editable = unsafeOriginal)
            val root = Node(children = mutableListOf(search, second, editable))
            val source = Source(active)
            var searchReads = 0
            var secondReads = 0
            source.onRead = {
                if (it === search && ++searchReads == 2) search.yOffset += 8
                if (it === second && ++secondReads == 2) changeSecond(second)
            }
            return (StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
                time = StrictGenericObservationBudget(nowNanos = { 0L }),
                qualifyGeometryRetry = true) as StrictGenericDetailedResult.Unavailable).result
        }
        val geometry = sample()
        assertEquals(Denial.WINDOW_CHANGED, geometry.reason)
        assertEquals(FailureStage.FINAL_VISIBLE_DATA, geometry.stage)
        assertTrue(geometry.geometryRetryEligible)
        for (change in listOf<(Node) -> Unit>({ it.label = "Changed" }, { it.editable = true },
                { it.description = "Changed" }, { it.resourceId = "changed" }, { it.clazz = "Changed" })) {
            val denied = sample(change)
            assertFalse(denied.geometryRetryEligible)
        }
        val unsafe = sample(unsafeOriginal = true)
        assertEquals(Denial.UNSAFE_CONTENT, unsafe.reason)
        assertFalse(unsafe.geometryRetryEligible)
        val foreign = sample({ it.header = it.header.copy(packageName = "foreign") })
        assertEquals(Denial.UNSAFE_CONTENT, foreign.reason)
        assertFalse(foreign.geometryRetryEligible)
    }

    @Test fun geometryRetryUsesOneDeadlineThreeSamplesAndNoActions() {
        val search = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(search))
        fun sample(source: Source) = StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
            time = StrictGenericObservationBudget(nowNanos = { 0L }), qualifyGeometryRetry = true)
        val source = Source(active)
        var initialReads = 0
        source.onRead = { if (it === search && ++initialReads == 2) search.yOffset += 8 }
        val transient = sample(source) as StrictGenericDetailedResult.Unavailable
        assertTrue(transient.result.geometryRetryEligible)
        val ready = sample(Source(active)) as StrictGenericDetailedResult.Ready<Node>
        var reads = 0
        var gates = 0
        var waits = 0
        var now = 0L
        fun budget() = StrictGenericObservationBudget(nowNanos = { now })
        fun pause(ms: Long) { assertEquals(40L, ms); waits++; now += ms * 1_000_000L }
        val stable = StrictGenericGeometryRetry.collect(active, budget(),
            observe = { if (++reads == 1) transient else ready },
            retryCurrent = { gates++; true }, pause = ::pause) as StrictGenericDetailedResult.Ready<Node>
        assertEquals(ready.planningWindow, stable.planningWindow)
        assertEquals(null, stable.geometryWitness)
        assertEquals(2, reads); assertEquals(3, gates); assertEquals(1, waits)

        reads = 0; gates = 0; waits = 0
        val exhausted = StrictGenericGeometryRetry.collect(active, budget(),
            observe = { reads++; transient }, retryCurrent = { gates++; true }, pause = ::pause)
            as StrictGenericDetailedResult.Unavailable
        assertEquals(transient.result, exhausted.result)
        assertEquals(null, exhausted.geometryWitness)
        assertEquals(3, reads); assertEquals(4, gates); assertEquals(2, waits)

        for (denial in listOf(
            StrictGenericPlanningResult.Unavailable(Denial.UNSAFE_CONTENT),
            StrictGenericPlanningResult.Unavailable(Denial.WINDOW_CHANGED, FailureStage.FINAL_VISIBLE_DATA),
            StrictGenericPlanningResult.Unavailable(Denial.WINDOW_CHANGED, FailureStage.FINAL_HEADER, geometryRetryEligible = true)
        )) {
            reads = 0; gates = 0; waits = 0
            val denied = StrictGenericDetailedResult.Unavailable(denial)
            val actual = StrictGenericGeometryRetry.collect(active, budget(), observe = { reads++; denied },
                retryCurrent = { gates++; true }, pause = ::pause) as StrictGenericDetailedResult.Unavailable
            assertEquals(denied.result, actual.result)
            assertEquals(1, reads); assertEquals(0, gates); assertEquals(0, waits)
        }

        reads = 0; gates = 0; waits = 0
        val gateDenied = StrictGenericGeometryRetry.collect(active, budget(), observe = { reads++; transient },
            retryCurrent = { ++gates == 1 }, pause = ::pause)
        assertEquals(null, gateDenied)
        assertEquals(1, reads); assertEquals(2, gates); assertEquals(1, waits)

        reads = 0; gates = 0
        val finalGateDenied = StrictGenericGeometryRetry.collect(active, budget(),
            observe = { if (++reads == 1) transient else ready }, retryCurrent = { ++gates < 3 }, pause = ::pause)
        assertEquals(null, finalGateDenied)
        assertEquals(2, reads); assertEquals(3, gates)

        reads = 0; gates = 0; waits = 0
        val expired = StrictGenericGeometryRetry.collect(active, budget(), observe = { reads++; transient },
            retryCurrent = { gates++; true }, pause = { waits++; now += 2_500_000_000L })
        assertEquals(Denial.TIME_BUDGET, (expired as StrictGenericDetailedResult.Unavailable).result.reason)
        assertEquals(1, reads); assertEquals(1, gates); assertEquals(1, waits)

        reads = 0
        val foreign = StrictGenericGeometryRetry.collect(active.copy(windowId = 99), budget(),
            observe = { reads++; ready }, retryCurrent = { error("Never retry a foreign Ready") })
        assertEquals(null, foreign)
        assertEquals(1, reads)

        var stopped = false
        reads = 0
        val cancelled = StrictGenericGeometryRetry.collect(active,
            StrictGenericObservationBudget(nowNanos = { now }, externalCheck = { check(!stopped) }),
            observe = { reads++; transient }, retryCurrent = { true }, pause = { stopped = true })
        assertEquals(Denial.TIME_BUDGET, (cancelled as StrictGenericDetailedResult.Unavailable).result.reason)
        assertEquals(1, reads)
    }

    @Test fun sameWindowRetryRejectsContentRoleTopologyAndSourceReplacementAndMissingWitness() {
        for (change in listOf<(Node, Node) -> Unit>(
            { _, child -> child.label = "Different" }, { _, child -> child.editable = true },
            { parent, _ -> parent.children.add(Node(label = "Additional")) },
            { parent, child -> parent.children[0] = Node(label = child.label, clickable = child.clickable, yOffset = child.yOffset) },
            { _, child -> child.header = child.header.copy(enabled = false) }
        )) {
            val search = Node(label = "Search", clickable = true)
            val root = Node(children = mutableListOf(search, Node(label = "Other", clickable = true)))
            fun sample(source: Source) = StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
                time = StrictGenericObservationBudget(nowNanos = { 0L }), qualifyGeometryRetry = true)
            val source = Source(active)
            var n = 0
            source.onRead = { if (it === search && ++n == 2) search.yOffset++ }
            val transient = sample(source) as StrictGenericDetailedResult.Unavailable
            assertTrue(transient.result.geometryRetryEligible)
            change(root, search)
            val later = sample(Source(active))
            var continuityDenials = 0
            var reads = 0
            val actual = StrictGenericGeometryRetry.collect(active, StrictGenericObservationBudget(nowNanos = { 0L }),
                observe = { if (++reads == 1) transient else later }, retryCurrent = { true }, pause = {},
                onContinuityDenied = { continuityDenials++ })
            assertEquals(null, actual)
            assertEquals(2, reads); assertEquals(1, continuityDenials)
        }
        var reads = 0
        var continuityDenials = 0
        val noWitness = StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(
            Denial.WINDOW_CHANGED, FailureStage.FINAL_VISIBLE_DATA, geometryRetryEligible = true))
        val actual = StrictGenericGeometryRetry.collect(active, StrictGenericObservationBudget(nowNanos = { 0L }),
            observe = { reads++; noWitness }, retryCurrent = { error("Missing witness cannot retry") },
            onContinuityDenied = { continuityDenials++ })
        assertEquals(null, actual); assertEquals(1, reads); assertEquals(1, continuityDenials)
    }
    @Test fun secondEligibleSampleCannotReplaceFirstNongeometryWitness() {
        val child = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(child))
        fun transient(): StrictGenericDetailedResult.Unavailable {
            val source = Source(active)
            var reads = 0
            source.onRead = { if (it === child && ++reads == 2) child.yOffset++ }
            return StrictGenericPlanningCollector.collectDetailed(root, active, source, viewportHeight = 800,
                time = StrictGenericObservationBudget(nowNanos = { 0L }), qualifyGeometryRetry = true)
                as StrictGenericDetailedResult.Unavailable
        }
        val first = transient()
        child.label = "Different"
        val second = transient()
        assertTrue(first.result.geometryRetryEligible && second.result.geometryRetryEligible)
        var samples = 0
        var denials = 0
        var gates = 0
        val actual = StrictGenericGeometryRetry.collect(active, StrictGenericObservationBudget(nowNanos = { 0L }),
            observe = { if (++samples == 1) first else second }, retryCurrent = { gates++; true }, pause = {},
            onContinuityDenied = { denials++ })
        assertEquals(null, actual); assertEquals(2, samples); assertEquals(1, denials); assertEquals(2, gates)
    }


    @Test fun searchLeaseGeometryRetryAcceptsOnlyFinalFreshGenerationAfterMatchedWitness() {
        val search = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(search))
        fun sample(source: Source) = StrictGenericPlanningCollector.collectDetailed(root, active, source,
            viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { 0L }),
            qualifyGeometryRetry = true)
        val source = Source(active)
        var initialReads = 0
        source.onRead = { if (it === search && ++initialReads == 2) search.yOffset += 8 }
        val transient = sample(source) as StrictGenericDetailedResult.Unavailable
        assertTrue(transient.result.geometryRetryEligible)
        val ready = sample(Source(active)) as StrictGenericDetailedResult.Ready<Node>
        val lease = StrictSearchEventLease("fixture.host", active.packageName)
        assertTrue(lease.launchGranted()); assertTrue(lease.targetVerified())
        var reads = 0
        var waits = 0
        val actual = StrictSearchGeometryRead.collect(lease, active,
            StrictGenericObservationBudget(nowNanos = { 0L }), leaseCurrent = lease::isLive,
            observe = {
                assertFalse(lease.cleanTarget())
                if (++reads == 1) transient else ready
            }, retryCurrent = { true },
            onSample = { assertFalse(lease.cleanTarget()) },
            pause = { _ ->
                waits++
                lease.observe(StrictSearchEventLease.Event.CONTENT, active.packageName, active.windowId)
                assertFalse(lease.cleanTarget())
            }) as StrictGenericDetailedResult.Ready<Node>
        assertEquals(ready.planningWindow, actual.planningWindow)
        assertNull(actual.geometryWitness)
        assertEquals(2, reads); assertEquals(1, waits)
        assertTrue(lease.cleanTarget())
    }

    @Test fun searchLeaseGeometryRejectsDirtyReadyRevokedOrMissingLeaseWithoutRetry() {
        val search = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(search))
        fun sample(source: Source) = StrictGenericPlanningCollector.collectDetailed(root, active, source,
            viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { 0L }),
            qualifyGeometryRetry = true)
        val source = Source(active)
        var initialReads = 0
        source.onRead = { if (it === search && ++initialReads == 2) search.yOffset += 8 }
        val transient = sample(source) as StrictGenericDetailedResult.Unavailable
        val ready = sample(Source(active))
        fun lease() = StrictSearchEventLease("fixture.host", active.packageName).also {
            assertTrue(it.launchGranted()); assertTrue(it.targetVerified())
        }

        val dirty = lease()
        var reads = 0
        var reason: StrictSearchGeometryRead.LeaseDenial? = null
        assertNull(StrictSearchGeometryRead.collect(dirty, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = dirty::isLive,
            observe = {
                reads++
                // Delivered after this sample's proof was issued, before
                // the complete stable result becomes available to the wrapper.
                dirty.observe(StrictSearchEventLease.Event.CONTENT, active.packageName, active.windowId)
                ready
            }, retryCurrent = { error("Ready must not trigger a new retry") },
            onLeaseDenied = { reason = it }))
        assertEquals(1, reads)
        assertEquals(StrictSearchGeometryRead.LeaseDenial.FINAL_PROOF_STALE, reason)
        assertFalse(dirty.cleanTarget())

        val revoked = lease()
        reads = 0
        assertNull(StrictSearchGeometryRead.collect(revoked, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = revoked::isLive, observe = { reads++; transient }, retryCurrent = { true },
            pause = { revoked.observe(StrictSearchEventLease.Event.STATE, "foreign.app", 99) },
            onLeaseDenied = { reason = it }))
        assertEquals(1, reads)
        assertEquals(StrictSearchGeometryRead.LeaseDenial.MISSING_OR_REVOKED, reason)
        assertFalse(revoked.isLive()); assertFalse(revoked.cleanTarget())

        val missing = lease()
        reads = 0
        assertNull(StrictSearchGeometryRead.collect(missing, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = { false }, observe = { reads++; ready }, retryCurrent = { error("Missing lease") },
            onLeaseDenied = { reason = it }))
        assertEquals(0, reads)
        assertEquals(StrictSearchGeometryRead.LeaseDenial.MISSING_OR_REVOKED, reason)
        assertFalse(missing.cleanTarget())
    }

    @Test fun searchLeaseGeometryNeverAcceptsUnavailableOrMismatchedWitness() {
        val search = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(search))
        fun sample(source: Source) = StrictGenericPlanningCollector.collectDetailed(root, active, source,
            viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { 0L }),
            qualifyGeometryRetry = true)
        val source = Source(active)
        var initialReads = 0
        source.onRead = { if (it === search && ++initialReads == 2) search.yOffset += 8 }
        val transient = sample(source) as StrictGenericDetailedResult.Unavailable
        search.label = "Different"
        val mismatch = sample(Source(active))
        val lease = StrictSearchEventLease("fixture.host", active.packageName).also {
            assertTrue(it.launchGranted()); assertTrue(it.targetVerified())
        }
        var reads = 0
        var witnessDenied = false
        assertNull(StrictSearchGeometryRead.collect(lease, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = lease::isLive, observe = { if (++reads == 1) transient else mismatch },
            retryCurrent = { true }, onWitnessDenied = { witnessDenied = true }, pause = {}))
        assertEquals(2, reads); assertTrue(witnessDenied); assertFalse(lease.cleanTarget())

        reads = 0
        val unsafe = StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(Denial.UNSAFE_CONTENT))
        val outcome = StrictSearchGeometryRead.collect(lease, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = lease::isLive, observe = { reads++; unsafe },
            retryCurrent = { error("Unsafe unavailable cannot retry") })
        assertEquals(unsafe.result, (outcome as StrictGenericDetailedResult.Unavailable).result)
        assertEquals(1, reads); assertFalse(lease.cleanTarget())

        var now = 0L
        reads = 0
        val timeout = StrictSearchGeometryRead.collect(lease, active, StrictGenericObservationBudget(nowNanos = { now }),
            leaseCurrent = lease::isLive, observe = { reads++; transient }, retryCurrent = { true },
            pause = { now += 2_500_000_000L })
        assertEquals(Denial.TIME_BUDGET, (timeout as StrictGenericDetailedResult.Unavailable).result.reason)
        assertEquals(1, reads); assertFalse(lease.cleanTarget())
    }

    @Test fun searchLeaseGeometryClosesExactAcceptedLeaseOnFinalDeadlineStopOrException() {
        val search = Node(label = "Search", clickable = true)
        val root = Node(children = mutableListOf(search))
        val ready = StrictGenericPlanningCollector.collectDetailed(root, active, Source(active),
            viewportHeight = 800, time = StrictGenericObservationBudget(nowNanos = { 0L }),
            qualifyGeometryRetry = true) as StrictGenericDetailedResult.Ready<Node>
        fun newLease() = StrictSearchEventLease("fixture.host", active.packageName).also {
            assertTrue(it.launchGranted()); assertTrue(it.targetVerified())
        }

        // Flip the clock ONLY once acceptance has made this exact lease clean.
        // No earlier check expires, hence the test exercises postaccept cleanup.
        val expired = newLease()
        var clockSawAccepted = false
        var reads = 0
        val result = StrictSearchGeometryRead.collect(expired, active,
            StrictGenericObservationBudget(nowNanos = {
                if (expired.cleanTarget()) {
                    clockSawAccepted = true
                    2_500_000_000L
                } else 0L
            }), leaseCurrent = expired::isLive, observe = { reads++; ready },
            retryCurrent = { error("Ready must not retry") })
        assertEquals(Denial.TIME_BUDGET, (result as StrictGenericDetailedResult.Unavailable).result.reason)
        assertTrue(clockSawAccepted)
        assertEquals(1, reads); assertFalse(expired.isLive()); assertFalse(expired.cleanTarget())

        val stopped = newLease()
        var cancellationSawAccepted = false
        reads = 0
        val cancelled = StrictSearchGeometryRead.collect(stopped, active,
            StrictGenericObservationBudget(nowNanos = { 0L }, externalCheck = {
                if (stopped.cleanTarget()) {
                    cancellationSawAccepted = true
                    error("Synthetic Stop")
                }
            }), leaseCurrent = stopped::isLive, observe = { reads++; ready },
            retryCurrent = { error("Ready must not retry") })
        assertEquals(Denial.TIME_BUDGET, (cancelled as StrictGenericDetailedResult.Unavailable).result.reason)
        assertTrue(cancellationSawAccepted)
        assertEquals(1, reads); assertFalse(stopped.isLive()); assertFalse(stopped.cleanTarget())

        val old = newLease()
        val newer = newLease()
        assertTrue(newer.acceptTargetProof(checkNotNull(newer.beginTargetProof()), active.packageName, active.windowId))
        reads = 0
        var reason: StrictSearchGeometryRead.LeaseDenial? = null
        val lost = StrictSearchGeometryRead.collect(old, active, StrictGenericObservationBudget(nowNanos = { 0L }),
            leaseCurrent = { old.isLive() && !old.cleanTarget() },
            observe = { reads++; ready }, retryCurrent = { error("Ready must not retry") },
            onLeaseDenied = { reason = it })
        assertNull(lost)
        assertEquals(StrictSearchGeometryRead.LeaseDenial.FINAL_PROOF_STALE, reason)
        assertEquals(1, reads); assertFalse(old.isLive()); assertFalse(old.cleanTarget())
        assertTrue(newer.isLive()); assertTrue(newer.cleanTarget())

        val failed = newLease()
        val failure = IllegalStateException("Synthetic postaccept failure")
        reads = 0
        val thrown = runCatching {
            StrictSearchGeometryRead.collect(failed, active, StrictGenericObservationBudget(nowNanos = { 0L }),
                leaseCurrent = { if (failed.cleanTarget()) throw failure else failed.isLive() },
                observe = { reads++; ready }, retryCurrent = { error("Ready must not retry") })
        }.exceptionOrNull()
        assertTrue(thrown === failure)
        assertEquals(1, reads); assertFalse(failed.isLive()); assertFalse(failed.cleanTarget())
    }

}
