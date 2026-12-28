package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.ExpectedClickMarker
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.Request
import com.silentexec.android.exec.StrictGenericActionGate.Target
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import org.junit.Assert.*
import org.junit.Test

class StrictGenericSearchEntryMarkerTest {
    private val pkg = "fixture.app"
    private val scope = StrictGenericSearchEntryMarker.SearchScope(pkg)

    private fun raw(id: Int, text: String = "", description: String = "", resource: String = "",
                    clickable: Boolean = false, editable: Boolean = false, checkable: Boolean = false) =
        UiNodeSnapshot(id, className = if (editable) "EditText" else "Button", text = text,
            contentDescription = description, resourceId = resource, left = 10, top = id * 40,
            right = 110, bottom = id * 40 + 32, isClickable = clickable,
            isEditable = editable, isCheckable = checkable)

    private fun frame(
        vararg nodes: UiNodeSnapshot, window: Int = 7, orientation: Int = 1, packageName: String = pkg,
        offeredIds: Set<Int> = nodes.map { it.id }.toSet(), disabled: Set<Int> = emptySet(),
        password: Set<Int> = emptySet(), folded: Map<Int, String> = emptyMap()
    ): StrictGenericDetailedResult.Ready<Int> {
        val bindings = nodes.map { n ->
            val candidate = CompressedUiElement(0, n.className,
                folded[n.id] ?: n.text.ifBlank { n.contentDescription }, n.centerX, n.centerY,
                n.isClickable, n.isEditable, n.isScrollable, n.isCheckable, false, false, n.resourceId)
            StrictGenericRawBinding(n.id, n, StrictGenericNodeHeader(packageName, window,
                n.isVisible, n.id !in disabled, n.id in password), candidate, listOf(n.id), n.id)
        }
        val offered = bindings.filter { it.sourceId in offeredIds }
        return StrictGenericDetailedResult.Ready(
            IndexedPlanningWindow(packageName, window, orientation, offered.map { it.candidate.copy(index = it.sourceId) }),
            bindings, offered.associate { it.sourceId to it.sourceId },
            bindings.filter { it.header.visible }.map {
                StrictGenericVisibleRecognitionNode(it.sourceId, it.rawSnapshot, it.header)
            }
        )
    }

    private val trigger = raw(1, description = "Search", clickable = true)
    private val field = raw(2, resource = "$pkg:id/search_input", editable = true)
    private val unrelated = raw(3, text = "Status", clickable = true)

    private fun marker(before: StrictGenericDetailedResult.Ready<Int> = frame(trigger)) =
        StrictGenericSearchEntryMarker.prepare(scope, before, 1)

    @Test fun actualOwnSearchSemanticsCanBindSameOrNewWindowField() {
        val before = frame(trigger)
        val marker = requireNotNull(marker(before))
        assertTrue(marker.matchesBefore(before))
        assertEquals(ExpectedClickMarker("OPEN_SEARCH_INPUT", false), marker.expectedClickMarker)
        val ticket = requireNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(before.planningWindow),
            CompactAgentTargetAdmission(setOf(1), setOf(1), emptySet()),
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = marker.expectedClickMarker)))
        assertTrue(marker.matchesTicket(ticket))
        val arbitrary = requireNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(before.planningWindow),
            CompactAgentTargetAdmission(setOf(1), setOf(1), emptySet()),
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = ExpectedClickMarker("arbitrary", false))))
        assertFalse(marker.matchesTicket(arbitrary))
        for (window in listOf(7, 8)) {
            val after = frame(field, unrelated, window = window)
            assertEquals(2, marker.findAfterField(after) { it.handle == 2 }?.sourceId)
        }
        // Arabic own text/description is supported without guessing a package ID.
        val ar = requireNotNull(marker(frame(raw(1, text = "بحث", clickable = true))))
        assertEquals(2, ar.findAfterField(frame(raw(2, description = "حقل البحث", editable = true))) { true }?.sourceId)
        assertNotNull(marker(frame(raw(1, resource = "$pkg:id/action_search", clickable = true))))
    }

    @Test fun triggerMustBeUniqueOwnSemanticAndExactOfferedClickable() {
        assertNull(marker(frame(trigger, raw(9, text = "Search", clickable = true), offeredIds = setOf(1))))
        assertNull(marker(frame(trigger, offeredIds = emptySet())))
        assertNull(marker(frame(trigger, disabled = setOf(1))))
        assertNull(marker(frame(trigger, password = setOf(1))))
        assertNull(marker(frame(raw(1, text = "Delete (Search)", clickable = true), folded = mapOf(1 to "Search"))))
        assertNull(marker(frame(raw(1, text = "Search results", clickable = true))))
        assertNull(marker(frame(raw(1, text = "Delete", resource = "$pkg:id/search_button", clickable = true))))
        assertNull(marker(frame(raw(1, resource = "foreign.app:id/search_button", clickable = true))))
        assertNull(marker(frame(raw(1, text = "Search", clickable = true, editable = true))))
        assertNull(marker(frame(raw(1, text = "Search", clickable = true, checkable = true))))
        assertNull(marker(frame(raw(1, text = "Search"))))
        assertNull(marker(frame(trigger, packageName = "foreign.app")))
    }

    @Test fun preexistingRecognizedFieldEvenHiddenOrDisabledBlocksNavigationMarker() {
        assertNull(marker(frame(trigger, field)))
        assertNull(marker(frame(trigger, field, offeredIds = setOf(1))))
        assertNull(marker(frame(trigger, field, disabled = setOf(2))))
        assertNull(marker(frame(trigger, raw(2, description = "Search field", editable = true))))
        val issued = requireNotNull(marker())
        assertFalse(issued.matchesBefore(frame(trigger, field)))
        assertFalse(issued.matchesBefore(frame(trigger, window = 8)))
        assertFalse(issued.matchesBefore(frame(trigger, orientation = 2)))
    }

    private data class OwnedNode(
        val raw: UiNodeSnapshot, val enabled: Boolean = true, val children: List<OwnedNode> = emptyList()
    )

    private fun collected(vararg children: OwnedNode): StrictGenericDetailedResult.Ready<OwnedNode> {
        val identity = StrictGenericWindowIdentity(pkg, 7, 1)
        val root = OwnedNode(raw(0).copy(className = "FrameLayout"), children = children.toList())
        val source = object : StrictGenericTreeSource<OwnedNode> {
            override fun currentWindow() = identity
            override fun header(node: OwnedNode) =
                StrictGenericNodeHeader(pkg, 7, true, node.enabled, false)
            override fun childCount(node: OwnedNode) = node.children.size
            override fun child(node: OwnedNode, index: Int) = node.children.getOrNull(index)
            override fun visibleSnapshot(node: OwnedNode, id: Int, parentId: Int) =
                node.raw.copy(id = id, parentId = parentId)
        }
        return StrictGenericPlanningCollector.collectDetailed(root, identity, source, viewportHeight = 1000)
            as StrictGenericDetailedResult.Ready<OwnedNode>
    }

    @Test fun actualCollectorRetainsDisabledRawRecognitionOutsideCompression() {
        val positive = collected(OwnedNode(trigger), OwnedNode(unrelated))
        val positiveId = positive.offeredSourceIds.entries.single {
            it.value == positive.visibleRecognitionInventory.single { raw -> raw.rawSnapshot.contentDescription == "Search" }.sourceId
        }.key
        assertNotNull(StrictGenericSearchEntryMarker.prepare(scope, positive, positiveId))
        val hiddenField = raw(4, resource = "$pkg:id/search_input", editable = true)
        val hiddenTrigger = raw(5, resource = "$pkg:id/search_button", clickable = true)
        for (hidden in listOf(hiddenField, hiddenTrigger)) {
            val actual = collected(OwnedNode(trigger), OwnedNode(unrelated), OwnedNode(hidden, enabled = false))
            val hiddenRaw = actual.visibleRecognitionInventory.single { it.rawSnapshot.resourceId == hidden.resourceId }
            assertFalse(hiddenRaw.header.enabled)
            assertFalse(actual.preDedupBindings.any { it.sourceId == hiddenRaw.sourceId })
            assertFalse(hiddenRaw.sourceId in actual.offeredSourceIds.values)
            val selected = actual.visibleRecognitionInventory.single { it.rawSnapshot.contentDescription == "Search" }
            val offeredId = actual.offeredSourceIds.entries.single { it.value == selected.sourceId }.key
            assertNull(StrictGenericSearchEntryMarker.prepare(scope, actual, offeredId))
        }
        val marker = requireNotNull(StrictGenericSearchEntryMarker.prepare(scope, positive, positiveId))
        val duplicateAfter = collected(OwnedNode(field), OwnedNode(hiddenField.copy(resourceId = "$pkg:id/search_field"), false))
        assertNull(marker.findAfterField(duplicateAfter) { true })
        // Android may suppress even the raw role of a disabled placeholder.
        val roleSuppressed = collected(OwnedNode(trigger), OwnedNode(hiddenField.copy(isEditable = false), false))
        val selected = roleSuppressed.visibleRecognitionInventory.single { it.rawSnapshot.contentDescription == "Search" }
        val offeredId = roleSuppressed.offeredSourceIds.entries.single { it.value == selected.sourceId }.key
        assertNull(StrictGenericSearchEntryMarker.prepare(scope, roleSuppressed, offeredId))
    }

    @Test fun unrelatedChangeOrUnsafeAfterFieldNeverProvesProgress() {
        val marker = requireNotNull(marker())
        assertNull(marker.findAfterField(frame(unrelated, window = 8)) { true })
        assertNull(marker.findAfterField(frame(field, window = 8, packageName = "foreign.app")) { true })
        assertNull(marker.findAfterField(frame(field, orientation = 2)) { true })
        assertNull(marker.findAfterField(frame(field, raw(4, text = "Search", editable = true), offeredIds = setOf(2))) { true })
        assertNull(marker.findAfterField(frame(field, offeredIds = emptySet())) { true })
        assertNull(marker.findAfterField(frame(field, disabled = setOf(2))) { true })
        assertNull(marker.findAfterField(frame(field, password = setOf(2))) { true })
        assertNull(marker.findAfterField(frame(field)) { false })
        assertNull(marker.findAfterField(frame(raw(2, text = "Search", clickable = true))) { true })
        assertNull(marker.findAfterField(frame(raw(2, text = "Search results", editable = true), folded = mapOf(2 to "Search"))) { true })
        assertNull(marker.findAfterField(frame(raw(2, description = "Password", resource = "$pkg:id/search_input", editable = true))) { true })
    }

    private fun clickReceipt(marker: StrictGenericSearchEntryMarker, begun: Boolean = true,
                             consumed: Boolean = true): StrictGenericActionGate.AttemptReceipt {
        val before = frame(trigger)
        val ticket = requireNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(before.planningWindow),
            CompactAgentTargetAdmission(setOf(1), setOf(1), emptySet()),
            Request(Kind.CLICK, Target.Id(1), expectedClickMarker = marker.expectedClickMarker)))
        val receipt = requireNotNull(StrictGenericActionGate.claim(ticket,
            StrictGenericPlanningResult.Ready(before.planningWindow), serviceConnected = true,
            policyAndApprovalCurrent = true, checkpointCurrent = true, cancelled = false))
        if (begun) assertTrue(receipt.beginAttempt(false))
        if (consumed) assertTrue(receipt.consumeDirectAttempt())
        return receipt
    }

    private fun typeTicket(after: StrictGenericDetailedResult.Ready<Int>, id: Int = 2) =
        requireNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(after.planningWindow),
            CompactAgentTargetAdmission(after.offeredSourceIds.keys, emptySet(),
                after.planningWindow.elements.filter { it.isEditable }.map { it.index }.toSet()),
            Request(Kind.TYPE, Target.Id(id), typedPayload = "private fixture query")))

    private fun continuity(after: StrictGenericDetailedResult.Ready<Int>, now: () -> Long = { 0L }):
        StrictGenericSearchInputContinuity<Int> {
        val marker = requireNotNull(marker())
        return requireNotNull(StrictGenericSearchInputContinuity.capture(marker, clickReceipt(marker),
            after, requireNotNull(marker.findAfterField(after) { true }), now))
    }

    @Test fun searchContinuationBindsExactNewWindowAndFieldAndConsumesOnce() {
        val post = frame(field, unrelated, window = 8)
        val fresh = frame(field, unrelated, window = 8)
        val token = continuity(post)
        val ticket = typeTicket(fresh)
        assertEquals(2, token.offeredId)
        assertTrue(token.matchesFresh(fresh))
        assertTrue(token.consume(fresh, ticket) { false })
        assertFalse(token.consume(fresh, ticket) { false })
        assertFalse(token.toString().contains("fixture"))
        assertFalse(token.toString().contains("private fixture query"))
    }

    @Test fun continuationRejectsAnyChangedFrameOrRawFieldBeforeType() {
        val after = frame(field, unrelated)
        val ticket = typeTicket(after)
        val original = after.preDedupBindings.single { it.sourceId == 2 }
        fun replacement(path: List<Int> = original.childPath, handle: Int = original.handle) =
            StrictGenericDetailedResult.Ready(after.planningWindow,
                after.preDedupBindings.map { binding ->
                    if (binding !== original) binding else StrictGenericRawBinding(binding.sourceId,
                        binding.rawSnapshot, binding.header, binding.candidate, path, handle)
                }, after.offeredSourceIds, after.visibleRecognitionInventory)
        val variants = listOf(frame(field, unrelated, window = 8),
            frame(field, unrelated, orientation = 2), frame(field, unrelated, packageName = "foreign.app"),
            frame(field.copy(text = "changed"), unrelated), frame(field, unrelated.copy(text = "other")),
            frame(field, unrelated, disabled = setOf(2)), replacement(path = listOf(99)), replacement(handle = 99))
        for (changed in variants) {
            val token = continuity(after)
            assertFalse(token.matchesFresh(changed))
            assertFalse(token.consume(changed, ticket) { false })
            assertFalse(token.consume(after, ticket) { false })
        }
        // An omitted but visible inventory change still rejects when compact
        // offered records and selected field identity are identical.
        val omitted = raw(9, text = "Other")
        val post = frame(field, omitted, offeredIds = setOf(2))
        val changed = frame(field, omitted.copy(text = "Changed"), offeredIds = setOf(2))
        assertEquals(post.planningWindow, changed.planningWindow)
        assertFalse(continuity(post).consume(changed, typeTicket(post)) { false })
    }

    @Test fun continuationRejectsWrongOfferedTypeCancellationExpiryAndPreclaim() {
        val post = frame(field, raw(3, description = "Other field", editable = true))
        val correct = typeTicket(post)
        val wrong = typeTicket(post, 3)
        val wrongToken = continuity(post)
        assertFalse(wrongToken.consume(post, wrong) { false })
        assertFalse(wrongToken.consume(post, correct) { false })
        val cancelled = continuity(post)
        assertFalse(cancelled.consume(post, correct) { true })
        assertFalse(cancelled.consume(post, correct) { false })
        var clock = 0L
        val expired = continuity(post) { clock }
        clock = 10_000_000_000L
        assertFalse(expired.isLive())
        assertFalse(expired.consume(post, correct) { false })
        val marker = requireNotNull(marker())
        val verified = requireNotNull(marker.findAfterField(post) { true })
        assertNull(StrictGenericSearchInputContinuity.capture(marker,
            clickReceipt(marker, begun = false, consumed = false), post, verified))
        assertNull(StrictGenericSearchInputContinuity.capture(marker,
            clickReceipt(marker, begun = true, consumed = false), post, verified))
        assertNull(StrictGenericSearchInputContinuity.capture(marker, clickReceipt(marker),
            post, post.preDedupBindings.single { it.sourceId == 3 }))
    }
}
