package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun explicitBootstrapRequiresUniqueSelectionAndNewStrictStableExternalWindow() {
        val root = Node(children = mutableListOf(Node(label = "Search", clickable = true)))
        val source = Source(active)
        val first = collect(root, source)
        val fresh = collect(root, source)
        assertTrue(first is StrictGenericPlanningResult.Ready)
        val candidate = LocalLauncherCandidate(active.packageName, "fixture.external.Main", "Budget",
            launcher = true, currentProfile = true, applicationEnabled = true, activityEnabled = true,
            exported = true, suspended = false, requiresPermission = false)
        val host = "com.silentexec.android.debug"
        fun select(rows: List<LocalLauncherCandidate>) =
            ExplicitAppIdentitySelector.select("open Budget", true, true, true, true, host, true, rows)
        val unique = select(listOf(candidate))
        val duplicate = candidate.copy(packageName = "fixture.second", activityName = "fixture.second.Main")
        val ambiguous = select(listOf(candidate, duplicate))
        assertEquals(ExplicitAppIdentityResult.Ambiguous, ambiguous)
        fun fence(selection: ExplicitAppIdentityResult = unique,
                  outcome: ExplicitAppLaunchDispatch.Outcome = ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) =
            StrictGenericBootstrapReadFence(selection, host, outcome)
        // Synthetic launch outcome only: this test never starts an app, a model, or a UI action.
        val accepted = fence()
        val plan = accepted.claimPlanningSnapshot(first, fresh, true, true, true, false)
        assertEquals(active.packageName, plan?.packageName)
        assertEquals(active.windowId, plan?.windowId)
        assertEquals(null, accepted.claimPlanningSnapshot(first, fresh, true, true, true, false))
        assertEquals(null, fence().claimPlanningSnapshot(first, first, true, true, true, false))
        assertEquals(null, fence(ambiguous).claimPlanningSnapshot(first, fresh, true, true, true, false))
        assertEquals(null, fence(outcome = ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED)
            .claimPlanningSnapshot(first, fresh, true, true, true, false))
        assertEquals(null, fence(select(listOf(duplicate))).claimPlanningSnapshot(first, fresh, true, true, true, false))
        assertEquals(null, fence().claimPlanningSnapshot(first, fresh, false, true, true, false))
        assertEquals(null, fence().claimPlanningSnapshot(first, fresh, true, false, true, false))
        assertEquals(null, fence().claimPlanningSnapshot(first, fresh, true, true, false, false))
        val stopped = fence()
        assertEquals(null, stopped.claimPlanningSnapshot(first, fresh, true, true, true, true))
        assertEquals(null, stopped.claimPlanningSnapshot(first, fresh, true, true, true, false))
        root.children.single()!!.label = "Changed search"
        val changed = collect(root, source)
        assertEquals(null, fence().claimPlanningSnapshot(first, changed, true, true, true, false))
        source.window = active.copy(windowId = 9)
        val unavailable = collect(root, source)
        assertEquals(null, fence().claimPlanningSnapshot(first, unavailable, true, true, true, false))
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


}
