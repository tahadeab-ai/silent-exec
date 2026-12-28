package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.ExpectedClickMarker
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.NodeKey
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import java.util.Locale

/**
 * Narrow local proof contract for opening a search input. The trusted caller
 * supplies the already user-approved search package scope; this object neither
 * grants approval nor decides that a user asked for search. No model text can
 * supply a marker definition. Only whole own-node semantics are recognized;
 * folded descendant labels or generic screen changes are not evidence.
 */
internal class StrictGenericSearchEntryMarker private constructor(
    private val packageName: String,
    private val windowId: Int,
    private val orientation: Int,
    private val offeredId: Int,
    private val sourceId: Int,
    private val nodeKey: NodeKey
) {
    data class SearchScope(val packageName: String) {
        override fun toString() = "SearchScope([redacted])"
    }

    val expectedClickMarker: ExpectedClickMarker
        get() = ExpectedClickMarker(KEY, requiresNewWindow = false)

    internal fun matchesTicket(ticket: Ticket): Boolean =
        ticket.kind == Kind.CLICK && ticket.expectedClickMarker == expectedClickMarker &&
            ticket.offeredId == offeredId && ticket.nodeKey == nodeKey &&
            ticket.planned.packageName == packageName && ticket.planned.windowId == windowId &&
            ticket.planned.orientation == orientation

    internal fun <N : Any> matchesBefore(frame: StrictGenericDetailedResult.Ready<N>): Boolean {
        val selected = selectBefore(SearchScope(packageName), frame, offeredId) ?: return false
        return frame.planningWindow.windowId == windowId && frame.planningWindow.orientation == orientation &&
            selected.sourceId == sourceId && NodeKey(selected.candidate.copy(index = 0)) == nodeKey
    }

    /**
     * The after binding comes from a separate strict active observation. A
     * new same-package window is allowed; it is not evidence by itself.
     * The platform adapter must check actual SET_TEXT availability and reprove
     * this newly offered field before publishing the marker.
     */
    internal fun <N : Any> findAfterField(
        frame: StrictGenericDetailedResult.Ready<N>,
        supportsSetText: (StrictGenericRawBinding<N>) -> Boolean
    ): StrictGenericRawBinding<N>? {
        if (!validFrame(packageName, frame) || frame.planningWindow.orientation != orientation) return null
        val recognized = frame.visibleRecognitionInventory.filter { indicatesField(packageName, it) }.singleOrNull()
            ?: return null
        val field = frame.preDedupBindings.singleOrNull { it.sourceId == recognized.sourceId } ?: return null
        if (!eligible(field) || !field.rawSnapshot.isEditable || !field.candidate.isEditable ||
            field.rawSnapshot.isCheckable || field.candidate.isCheckable ||
            normalize(field.rawSnapshot.contentDescription).let { it.isNotEmpty() && it !in fieldLabels } ||
            !isOffered(frame, field) || !supportsSetText(field)) return null
        return field
    }

    override fun toString() = "StrictGenericSearchEntryMarker([redacted])"

    companion object {
        private const val KEY = "OPEN_SEARCH_INPUT"
        private val triggerLabels = setOf(
            "search", "open search", "بحث", "البحث", "فتح البحث", "ابحث", "أبحث"
        )
        private val fieldLabels = setOf(
            "search", "search input", "search field", "search query", "search box",
            "بحث", "البحث", "حقل البحث", "مربع البحث", "ابحث", "أبحث", "ابحث عن", "بحث عن"
        )
        // Generic resource entry-name conventions, never an app-specific ID.
        private val triggerEntries = setOf(
            "search", "search_button", "search_icon", "menu_search", "action_search", "menuitem_search"
        )
        private val fieldEntries = setOf(
            "search", "search_input", "search_field", "search_query", "search_box",
            "search_src_text", "search_edit_text"
        )

        fun <N : Any> prepare(
            scope: SearchScope, initial: StrictGenericDetailedResult.Ready<N>, offeredId: Int
        ): StrictGenericSearchEntryMarker? {
            val selected = selectBefore(scope, initial, offeredId) ?: return null
            val window = initial.planningWindow
            return StrictGenericSearchEntryMarker(scope.packageName, window.windowId,
                window.orientation, offeredId, selected.sourceId, NodeKey(selected.candidate.copy(index = 0)))
        }

        private fun normalize(value: String): String =
            value.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

        private fun ownLabels(raw: UiNodeSnapshot): List<String> =
            listOf(raw.text, raw.contentDescription).map(::normalize).filter { it.isNotEmpty() }

        private fun ownEntry(packageName: String, raw: UiNodeSnapshot): String? {
            val resource = raw.resourceId
            val prefix = resource.substringBefore(":id/", "")
            if (prefix != packageName && prefix != "android") return null
            return resource.substringAfter(":id/", "").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
        }

        private fun eligible(binding: StrictGenericRawBinding<*>): Boolean =
            binding.header.visible && binding.header.enabled && !binding.header.password &&
                binding.rawSnapshot.isVisible && binding.rawSnapshot.width > 0 && binding.rawSnapshot.height > 0

        // Recognition counts the complete raw visible inventory, including
        // disabled/nonactionable blank resource-only controls removed by compression.
        // An exact disabled resource token is conservative ambiguity even if the
        // platform suppresses its role. Only enabled offered raw bindings can act.
        private fun indicatesTrigger(packageName: String, node: StrictGenericVisibleRecognitionNode): Boolean {
            val raw = node.rawSnapshot
            val resourceMatch = ownEntry(packageName, raw)?.let { it in triggerEntries } == true
            return raw.isVisible && !raw.isEditable &&
                ((raw.isClickable && (ownLabels(raw).any { it in triggerLabels } || resourceMatch)) ||
                    (!node.header.enabled && resourceMatch))
        }

        private fun indicatesField(packageName: String, node: StrictGenericVisibleRecognitionNode): Boolean {
            val raw = node.rawSnapshot
            val resourceMatch = ownEntry(packageName, raw)?.let { it in fieldEntries } == true
            return raw.isVisible &&
                ((raw.isEditable && (ownLabels(raw).any { it in fieldLabels } || resourceMatch)) ||
                    (!node.header.enabled && resourceMatch))
        }

        private fun <N : Any> selectBefore(
            scope: SearchScope, frame: StrictGenericDetailedResult.Ready<N>, offeredId: Int
        ): StrictGenericRawBinding<N>? {
            if (!validFrame(scope.packageName, frame) ||
                frame.visibleRecognitionInventory.any { indicatesField(scope.packageName, it) }) return null
            val recognized = frame.visibleRecognitionInventory.filter { indicatesTrigger(scope.packageName, it) }.singleOrNull()
                ?: return null
            val trigger = frame.preDedupBindings.singleOrNull { it.sourceId == recognized.sourceId } ?: return null
            if (!eligible(trigger) || trigger.rawSnapshot.isCheckable || !trigger.candidate.isClickable ||
                trigger.candidate.isEditable || trigger.candidate.isCheckable ||
                ownLabels(trigger.rawSnapshot).any { it !in triggerLabels } ||
                frame.offeredSourceIds[offeredId] != trigger.sourceId || !isOffered(frame, trigger)) return null
            return trigger
        }

        private fun <N : Any> isOffered(
            frame: StrictGenericDetailedResult.Ready<N>, binding: StrictGenericRawBinding<N>
        ): Boolean {
            val index = frame.offeredSourceIds.entries.singleOrNull { it.value == binding.sourceId }?.key ?: return false
            return frame.planningWindow.elements.singleOrNull { it.index == index } ==
                binding.candidate.copy(index = index)
        }

        private fun <N : Any> validFrame(packageName: String, frame: StrictGenericDetailedResult.Ready<N>): Boolean {
            val window = frame.planningWindow
            val bindings = frame.preDedupBindings
            val offered = frame.offeredSourceIds
            val inventory = frame.visibleRecognitionInventory
            val bySource = inventory.associateBy { it.sourceId }
            return packageName.isNotBlank() && window.packageName == packageName && window.windowId >= 0 &&
                window.orientation in 1..2 && bindings.size in 1..IndexedTreeLimits.MAX_NODES &&
                inventory.size in 1..IndexedTreeLimits.MAX_NODES && bySource.size == inventory.size &&
                inventory.all { it.header.packageName == packageName && it.header.windowId == window.windowId &&
                    it.header.visible && !it.header.password && it.rawSnapshot.isVisible && it.rawSnapshot.id == it.sourceId } &&
                bindings.all { binding -> bySource[binding.sourceId]?.let {
                    it.header == binding.header && it.rawSnapshot == binding.rawSnapshot
                } == true } &&
                bindings.map { it.sourceId }.toSet().size == bindings.size &&
                offered.values.toSet().size == offered.size &&
                window.elements.map { it.index }.toSet().size == window.elements.size &&
                offered.keys == window.elements.map { it.index }.toSet() &&
                window.elements.all { element ->
                    bindings.singleOrNull { it.sourceId == offered[element.index] }
                        ?.candidate?.copy(index = element.index) == element
                }
        }
    }
}
