package com.silentexec.android.exec

import java.util.Collections

/** Internal, local-only observation authority. It does not authorize a dispatch. */
internal data class StrictGenericWindowIdentity(val packageName: String, val windowId: Int, val orientation: Int)

/** Structural metadata only; never reads content from an inactive window. */
internal data class StrictGenericWindowEntry(
    val id: Int, val application: Boolean, val active: Boolean
)

internal object StrictGenericWindowGate {
    fun accepts(root: StrictGenericWindowIdentity?, activeWindowRoot: StrictGenericWindowIdentity?,
                entries: List<StrictGenericWindowEntry>, selfPackages: Set<String>): Boolean {
        if (root == null || root != activeWindowRoot || root.packageName.isBlank() ||
            root.packageName in selfPackages || root.windowId < 0 ||
            root.orientation !in 1..2 || entries.size > 64 ||
            entries.any { it.id < 0 } || entries.map { it.id }.toSet().size != entries.size) return false
        val active = entries.singleOrNull { it.active } ?: return false
        return active.application && active.id == root.windowId
    }
}

/** No text or content description in this first-pass structure. */
internal data class StrictGenericNodeHeader(
    val packageName: String, val windowId: Int,
    val visible: Boolean, val enabled: Boolean, val password: Boolean
)

internal interface StrictGenericTreeSource<N : Any> {
    fun currentWindow(): StrictGenericWindowIdentity?
    fun header(node: N): StrictGenericNodeHeader?
    fun childCount(node: N): Int
    fun child(node: N, index: Int): N?
    /** Called only after complete structural validation, for visible nodes. */
    fun visibleSnapshot(node: N, id: Int, parentId: Int): UiNodeSnapshot?
}

internal sealed interface StrictGenericPlanningResult {
    enum class Denial { WINDOW_UNAVAILABLE, TREE_INCOMPLETE, UNSAFE_CONTENT, WINDOW_CHANGED, NO_TARGETS, TIME_BUDGET }
    data class Unavailable(val reason: Denial) : StrictGenericPlanningResult
    /** Frozen offered map, not a mutable service cache or proof of later state. */
    data class Ready(val planningWindow: IndexedPlanningWindow) : StrictGenericPlanningResult {
        override fun toString(): String = "Ready(strictLocalPlanningSnapshot)"
    }
}

/**
 * One monotonic deadline shared by active-window acquisition and all tree reads.
 * A blocked Binder call cannot be interrupted here; on return its result is
 * rejected and no additional Binder call or publication occurs.
 */
internal class StrictGenericObservationBudget(
    private val nowNanos: () -> Long = { System.nanoTime() },
    private val startedNanos: Long = nowNanos()
) {
    class Exceeded : RuntimeException()

    fun check() {
        val elapsed = nowNanos() - startedNanos
        if (elapsed < 0L || elapsed >= 2_500_000_000L) throw Exceeded()
    }

    fun <T> call(read: () -> T): T {
        check()
        val value = try {
            read()
        } catch (failure: Exception) {
            check() // a slow failing remote call is still a timeout
            throw failure
        }
        check()
        return value
    }
}

/**
 * Complete bounded structural scan, then local lexical guard, then compression.
 * An unavailable/foreign/password/partial window never returns a record.
 * Accessibility cannot positively attest FLAG_SECURE or an atomic frozen OS
 * tree; later dispatch must revalidate its exact target and foreground.
 * No Android action, callback, model, log, or persistence is involved.
 */
internal object StrictGenericPlanningCollector {
    private const val MAX_FIELD_CHARS = 4096
    private const val MAX_TOTAL_CHARS = 131_072
    private data class Entry<N : Any>(
        val node: N, val header: StrictGenericNodeHeader, val id: Int, val parentId: Int, val childCount: Int
    )

    fun <N : Any> collect(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String = "", viewportHeight: Int,
        time: StrictGenericObservationBudget = StrictGenericObservationBudget()
    ): StrictGenericPlanningResult = runCatching {
        collectChecked(root, expected, source, goal, viewportHeight, time)
    }.getOrElse {
        StrictGenericPlanningResult.Unavailable(if (it is StrictGenericObservationBudget.Exceeded)
            StrictGenericPlanningResult.Denial.TIME_BUDGET else StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
    }

    private fun <N : Any> collectChecked(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String, viewportHeight: Int, time: StrictGenericObservationBudget
    ): StrictGenericPlanningResult {
        fun unavailable(reason: StrictGenericPlanningResult.Denial) = StrictGenericPlanningResult.Unavailable(reason)
        if (time.call { source.currentWindow() } != expected || viewportHeight <= 0)
            return unavailable(StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
        val entries = mutableListOf<Entry<N>>()
        val budget = IndexedTreeLimits.Budget()
        val visited = HashSet<N>()
        var denial = StrictGenericPlanningResult.Denial.TREE_INCOMPLETE
        fun walk(node: N, parentId: Int, parentVisible: Boolean, depth: Int): Boolean {
            if (!budget.visit(depth) || !visited.add(node)) return false
            val header = time.call { source.header(node) } ?: return false
            if (header.packageName != expected.packageName || header.windowId != expected.windowId ||
                header.password) {
                denial = StrictGenericPlanningResult.Denial.UNSAFE_CONTENT
                return false
            }
            // A visible descendant with an invisible ancestor is not a
            // coherent offered tree. Never fold its label across that boundary.
            if (header.visible && !parentVisible) return false
            val count = time.call { source.childCount(node) }
            if (count !in 0..IndexedTreeLimits.MAX_NODES ||
                count > IndexedTreeLimits.MAX_NODES - entries.size - 1) return false
            val id = entries.size + 1
            entries.add(Entry(node, header, id, parentId, count))
            for (index in 0 until count) {
                val child = time.call { source.child(node, index) } ?: return false
                if (!walk(child, id, header.visible, depth + 1)) return false
            }
            // Missing/replaced children are checked again before content is returned.
            return true
        }
        if (!walk(root, -1, true, 0) || budget.incomplete) return unavailable(denial)
        if (entries.size <= 1 || !entries.first().header.visible)
            return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        if (time.call { source.currentWindow() } != expected)
            return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
        val snapshots = ArrayList<UiNodeSnapshot>()
        var totalChars = 0L
        for (entry in entries) {
            val current = time.call { source.header(entry.node) }
            if (current != entry.header || time.call { source.childCount(entry.node) } != entry.childCount)
                return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            if (!entry.header.visible) continue
            val node = time.call { source.visibleSnapshot(entry.node, entry.id, entry.parentId) }
                ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            if (time.call { source.header(entry.node) } != entry.header || node.id != entry.id ||
                node.parentId != entry.parentId || !node.isVisible)
                return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            val fields = listOf(node.text, node.contentDescription, node.resourceId, node.className)
            if (fields.any { it.length > MAX_FIELD_CHARS })
                return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            totalChars += fields.sumOf { it.length }.toLong()
            if (totalChars > MAX_TOTAL_CHARS)
                return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            // Disabled controls are still scanned for sensitive text, but
            // cannot be offered as actionable controls.
            snapshots.add(node)
        }
        // Same tree topology/child identities, not merely the same app name.
        val byId = entries.associateBy { it.id }
        val children = entries.groupBy { it.parentId }
        val originalSnapshots = snapshots.associateBy { it.id }
        for (entry in entries) {
            if (time.call { source.header(entry.node) } != entry.header || time.call { source.childCount(entry.node) } != entry.childCount)
                return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            val knownChildren = children[entry.id].orEmpty()
            if (knownChildren.size != entry.childCount) return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            for (index in knownChildren.indices) {
                if (time.call { source.child(entry.node, index) } != knownChildren[index].node)
                    return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            }
            // A refreshed node with identical structural identity can have
            // new text, roles, bounds or resource ID. Compare the final full
            // visible observation, never only the node/header or compressed label.
            if (entry.header.visible) {
                if (time.call { source.header(entry.node) } != entry.header)
                    return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
                val finalSnapshot = time.call { source.visibleSnapshot(entry.node, entry.id, entry.parentId) }
                if (finalSnapshot == null || finalSnapshot != originalSnapshots[entry.id] ||
                    time.call { source.header(entry.node) } != entry.header)
                    return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
            }
        }
        if (time.call { source.currentWindow() } != expected)
            return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
        time.check()
        if (SensitiveScreenGuard.hasSensitivePlanningContent(snapshots))
            return unavailable(StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        time.check()
        val offeredNodes = snapshots.map { node ->
            if (byId[node.id]?.header?.enabled == true) node
            else node.copy(isClickable = false, isEditable = false, isScrollable = false,
                isCheckable = false, canScrollForward = false, canScrollBackward = false)
        }
        val compact = TreeCompressor.compress(offeredNodes, goal.split(Regex("\\s+")).filter { it.length >= 2 },
            viewportHeight, TreeCompressor.MAX_AGENT_ELEMENTS)
        time.check()
        if (compact.isEmpty()) return unavailable(StrictGenericPlanningResult.Denial.NO_TARGETS)
        if (time.call { source.currentWindow() } != expected)
            return unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
        return StrictGenericPlanningResult.Ready(IndexedPlanningWindow(expected.packageName, expected.windowId,
            expected.orientation, Collections.unmodifiableList(ArrayList(compact))))
    }
}
