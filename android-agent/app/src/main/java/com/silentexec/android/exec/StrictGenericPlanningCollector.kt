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
    // Fixed local categories only: no package, node ID, text, geometry or hash.
    enum class FailureStage {
        ACTIVE_AFTER_STRUCTURE, CONTENT_HEADER, CONTENT_COUNT, CONTENT_POST_READ_HEADER,
        CONTENT_DATA, FINAL_HEADER, FINAL_COUNT, FINAL_CHILD_ID,
        FINAL_VISIBLE_REFRESH, FINAL_VISIBLE_MISSING, FINAL_VISIBLE_DATA,
        FINAL_POST_READ_HEADER, ACTIVE_BEFORE_GUARD, ACTIVE_BEFORE_RETURN
    }
    data class Unavailable(val reason: Denial, val stage: FailureStage? = null,
                           val geometryRetryEligible: Boolean = false) : StrictGenericPlanningResult
    /** Frozen offered map, not a mutable service cache or proof of later state. */
    data class Ready(val planningWindow: IndexedPlanningWindow) : StrictGenericPlanningResult {
        override fun toString(): String = "Ready(strictLocalPlanningSnapshot)"
    }
}

/**
 * Transient, service-local binding from the fully validated raw node to its
 * pre-dedup compressed candidate. [childPath] is the ordered child-index path
 * from the active root (empty for root), including the node's own child index.
 * A handle/path is not dispatch authority. Do not retain or export this object.
 */
internal class StrictGenericRawBinding<N : Any>(
    val sourceId: Int,
    val rawSnapshot: UiNodeSnapshot,
    val header: StrictGenericNodeHeader,
    val candidate: CompressedUiElement,
    val childPath: List<Int>,
    val handle: N
) {
    val foldedLabel: String get() = candidate.label
    override fun toString(): String = "StrictGenericRawBinding(redacted)"
}

/**
 * Transient recognition data for every validated visible node, including
 * disabled or nonactionable resource-only controls omitted by compression.
 * No live node handle; never model input, logging, cache or persistence.
 */
internal data class StrictGenericVisibleRecognitionNode(
    val sourceId: Int,
    val rawSnapshot: UiNodeSnapshot,
    val header: StrictGenericNodeHeader
) {
    override fun toString(): String = "StrictGenericVisibleRecognitionNode(redacted)"
}

/** No new public/model observation type; only a local, transient service result. */
internal sealed interface StrictGenericDetailedResult<out N : Any> {
    class Ready<N : Any>(
        val planningWindow: IndexedPlanningWindow,
        val preDedupBindings: List<StrictGenericRawBinding<N>>,
        val offeredSourceIds: Map<Int, Int>,
        val visibleRecognitionInventory: List<StrictGenericVisibleRecognitionNode>,
        internal val geometryWitness: StrictGenericGeometryWitness? = null
    ) : StrictGenericDetailedResult<N> {
        override fun toString(): String = "StrictGenericDetailedResult.Ready(redacted)"
    }
    data class Unavailable(val result: StrictGenericPlanningResult.Unavailable,
                           internal val geometryWitness: StrictGenericGeometryWitness? = null) : StrictGenericDetailedResult<Nothing> {
        override fun toString(): String = "Unavailable($result)"
    }
}

/**
 * One monotonic deadline shared by active-window acquisition and all tree reads.
 * A blocked Binder call cannot be interrupted here; on return its result is
 * rejected and no additional Binder call or publication occurs.
 */
internal class StrictGenericObservationBudget(
    private val nowNanos: () -> Long = { System.nanoTime() },
    private val startedNanos: Long = nowNanos(),
    private val externalCheck: (() -> Unit)? = null
) {
    class Exceeded : RuntimeException()

    private fun checkOwnDeadline() {
        val elapsed = nowNanos() - startedNanos
        if (elapsed < 0L || elapsed >= 2_500_000_000L) throw Exceeded()
    }

    fun check() {
        checkOwnDeadline()
        // A caller may impose a stricter post-action deadline or cancellation
        // fence. It cannot extend this budget; any failure is sanitized.
        val check = externalCheck ?: return
        try {
            check()
        } catch (_: Throwable) {
            throw Exceeded()
        }
        checkOwnDeadline()
    }

    /** Enforce an additional caller fence without resetting the original deadline. */
    internal fun restrictedBy(check: () -> Unit): StrictGenericObservationBudget =
        StrictGenericObservationBudget(nowNanos, startedNanos) {
            externalCheck?.invoke()
            check()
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
 * Bounded transient exact normalized frame witness. Only a complete lexical-
 * safe opt-in frame can create one. Ordinary callers never retain the witness
 * after the shared helper returns. The local Search preclaim holder may retain
 * only the final stable witness until one bounded geometry replan or discard.
 * Android node equality is the same
 * source/window identity check used by strict reproof; indistinguishable
 * platform source replacements remain an Android limitation.
 */
internal class StrictGenericGeometryWitness(
    private val identity: StrictGenericWindowIdentity,
    members: List<Member>,
    bounds: List<Bounds?>
) {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        override fun toString(): String = "GeometryBounds(redacted)"
    }
    data class Member(val sourceId: Int, val parentId: Int, val childIndex: Int, val childCount: Int,
                      val header: StrictGenericNodeHeader, val normalized: UiNodeSnapshot?, val handle: Any) {
        override fun toString(): String = "GeometryMember(redacted)"
    }
    private val members = Collections.unmodifiableList(ArrayList(members))
    private val bounds = Collections.unmodifiableList(ArrayList(bounds))
    init { require(this.members.size == this.bounds.size) }

    /** Stronger cross-frame classification: actual bounds, and ONLY bounds, changed. */
    internal fun differsOnlyInBounds(other: StrictGenericGeometryWitness, time: StrictGenericObservationBudget): Boolean {
        if (!matches(other, time)) return false
        var changed = false
        for (index in bounds.indices) {
            time.check()
            if (bounds[index] != other.bounds[index]) changed = true
        }
        time.check()
        return changed
    }

    fun matches(other: StrictGenericGeometryWitness, time: StrictGenericObservationBudget): Boolean {
        time.check()
        if (identity != other.identity || members.size != other.members.size) return false
        for (index in members.indices) {
            time.check()
            if (members[index] != other.members[index]) return false
        }
        time.check()
        return true
    }
    override fun toString(): String = "GeometryWitness(redacted)"
}

/**
 * Only the explicit pre-click read can use this local stabilization helper.
 * It never authorizes or dispatches an action. Every sample is one independent
 * strict complete observation within the same caller-owned 2.5s deadline.
 */
internal object StrictGenericGeometryRetry {
    private const val MAX_ATTEMPTS = 3
    private const val PAUSE_MS = 40L

    fun onlyBoundsChanged(original: UiNodeSnapshot, finalSnapshot: UiNodeSnapshot): Boolean =
        original != finalSnapshot && finalSnapshot.copy(left = original.left, top = original.top,
            right = original.right, bottom = original.bottom) == original

    fun <N : Any> collect(
        expected: StrictGenericWindowIdentity,
        time: StrictGenericObservationBudget,
        observe: () -> StrictGenericDetailedResult<N>,
        retryCurrent: () -> Boolean,
        onSample: (StrictGenericPlanningResult.Unavailable) -> Unit = {},
        onContinuityDenied: () -> Unit = {},
        pause: (Long) -> Unit = { Thread.sleep(it) },
        // Search mission only: capture the final stable witness into its private preclaim holder.
        // Ordinary callers receive no witness; no callback on unavailable or foreign frames.
        onFinalReadyWitness: ((StrictGenericGeometryWitness) -> Unit)? = null
    ): StrictGenericDetailedResult<N>? {
        return try {
            var baseline: StrictGenericGeometryWitness? = null
            repeat(MAX_ATTEMPTS) { attempt ->
                val result = time.call(observe)
                time.check()
                @Suppress("UNCHECKED_CAST")
                val ready = result as? StrictGenericDetailedResult.Ready<N>
                if (ready != null) {
                    val window = ready.planningWindow
                    if (window.packageName != expected.packageName ||
                        window.windowId != expected.windowId || window.orientation != expected.orientation) return null
                    val first = baseline
                    if (first != null) {
                        val later = ready.geometryWitness
                        if (later == null || !first.matches(later, time)) {
                            onContinuityDenied()
                            return null
                        }
                        if (!time.call(retryCurrent)) return null
                    }
                    // Strip all extra transient witness data from the returned frame.
                    time.check()
                    if (onFinalReadyWitness != null) {
                        val proved = ready.geometryWitness ?: return null
                        onFinalReadyWitness(proved)
                        time.check()
                    }
                    return StrictGenericDetailedResult.Ready(ready.planningWindow, ready.preDedupBindings,
                        ready.offeredSourceIds, ready.visibleRecognitionInventory)
                }
                val unavailable = result as StrictGenericDetailedResult.Unavailable
                val denied = unavailable.result
                onSample(denied)
                time.check()
                if (denied.reason != StrictGenericPlanningResult.Denial.WINDOW_CHANGED ||
                    denied.stage != StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA ||
                    !denied.geometryRetryEligible) return StrictGenericDetailedResult.Unavailable(denied)
                val witness = unavailable.geometryWitness
                val first = baseline
                if (witness == null || (first != null && !first.matches(witness, time))) {
                    onContinuityDenied()
                    return null
                }
                if (first == null) baseline = witness
                if (attempt == MAX_ATTEMPTS - 1) return StrictGenericDetailedResult.Unavailable(denied)
                // Both sides of the bounded wait require the same reviewed
                // installation, actual service/active window and Stop fence.
                if (!time.call(retryCurrent)) return null
                time.call {
                    try { pause(PAUSE_MS) } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw interrupted
                    }
                }
                if (!time.call(retryCurrent)) return null
            }
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: StrictGenericObservationBudget.Exceeded) {
            StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.TIME_BUDGET))
        }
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
        val node: N, val header: StrictGenericNodeHeader, val id: Int, val parentId: Int, val childIndex: Int, val childCount: Int
    )

    // The ordinary strict observer never builds or returns raw bindings.
    fun <N : Any> collect(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String = "", viewportHeight: Int,
        time: StrictGenericObservationBudget = StrictGenericObservationBudget()
    ): StrictGenericPlanningResult =
        when (val result = collectInternal(root, expected, source, goal, viewportHeight, time, captureOrigins = false)) {
            is StrictGenericDetailedResult.Ready<*> -> StrictGenericPlanningResult.Ready(result.planningWindow)
            is StrictGenericDetailedResult.Unavailable -> result.result
        }

    /** For an immediate service-owned binding operation, never model input or cache. */
    fun <N : Any> collectDetailed(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String = "", viewportHeight: Int,
        time: StrictGenericObservationBudget = StrictGenericObservationBudget(),
        qualifyGeometryRetry: Boolean = false
    ): StrictGenericDetailedResult<N> =
        collectInternal(root, expected, source, goal, viewportHeight, time, captureOrigins = true,
            qualifyGeometryRetry = qualifyGeometryRetry)

    private fun <N : Any> collectInternal(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String, viewportHeight: Int, time: StrictGenericObservationBudget, captureOrigins: Boolean,
        qualifyGeometryRetry: Boolean = false
    ): StrictGenericDetailedResult<N> = runCatching {
        collectChecked(root, expected, source, goal, viewportHeight, time, captureOrigins, qualifyGeometryRetry)
    }.getOrElse {
        StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(
            if (it is StrictGenericObservationBudget.Exceeded) StrictGenericPlanningResult.Denial.TIME_BUDGET
            else StrictGenericPlanningResult.Denial.TREE_INCOMPLETE))
    }

    private fun <N : Any> collectChecked(
        root: N, expected: StrictGenericWindowIdentity, source: StrictGenericTreeSource<N>,
        goal: String, viewportHeight: Int, time: StrictGenericObservationBudget, captureOrigins: Boolean,
        qualifyGeometryRetry: Boolean
    ): StrictGenericDetailedResult<N> {
        fun unavailable(reason: StrictGenericPlanningResult.Denial,
                        stage: StrictGenericPlanningResult.FailureStage? = null) =
            StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(reason, stage))
        fun changed(stage: StrictGenericPlanningResult.FailureStage) =
            unavailable(StrictGenericPlanningResult.Denial.WINDOW_CHANGED, stage)

        // A newly refreshed protected or foreign node is a terminal safety
        // denial, not an ordinary transient tree change.
        fun unsafe(header: StrictGenericNodeHeader) =
            header.password || header.packageName != expected.packageName || header.windowId != expected.windowId
        fun headerFailure(current: StrictGenericNodeHeader?, previous: StrictGenericNodeHeader,
                          stage: StrictGenericPlanningResult.FailureStage): StrictGenericDetailedResult.Unavailable? =
            when {
                current != null && unsafe(current) -> unavailable(StrictGenericPlanningResult.Denial.UNSAFE_CONTENT, stage)
                current != previous -> changed(stage)
                else -> null
            }
        if (time.call { source.currentWindow() } != expected || viewportHeight <= 0)
            return unavailable(StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
        val entries = mutableListOf<Entry<N>>()
        val budget = IndexedTreeLimits.Budget()
        val visited = HashSet<N>()
        var denial = StrictGenericPlanningResult.Denial.TREE_INCOMPLETE
        fun walk(node: N, parentId: Int, childIndex: Int, parentVisible: Boolean, depth: Int): Boolean {
            if (!budget.visit(depth) || !visited.add(node)) return false
            val header = time.call { source.header(node) } ?: return false
            if (unsafe(header)) {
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
            entries.add(Entry(node, header, id, parentId, childIndex, count))
            for (index in 0 until count) {
                val child = time.call { source.child(node, index) } ?: return false
                if (!walk(child, id, index, header.visible, depth + 1)) return false
            }
            // Missing/replaced children are checked again before content is returned.
            return true
        }
        if (!walk(root, -1, -1, true, 0) || budget.incomplete) return unavailable(denial)
        if (entries.size <= 1 || !entries.first().header.visible)
            return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
        if (time.call { source.currentWindow() } != expected)
            return changed(StrictGenericPlanningResult.FailureStage.ACTIVE_AFTER_STRUCTURE)
        val snapshots = ArrayList<UiNodeSnapshot>()
        var totalChars = 0L
        for (entry in entries) {
            headerFailure(time.call { source.header(entry.node) }, entry.header,
                StrictGenericPlanningResult.FailureStage.CONTENT_HEADER)?.let { return it }
            if (time.call { source.childCount(entry.node) } != entry.childCount)
                return changed(StrictGenericPlanningResult.FailureStage.CONTENT_COUNT)
            if (!entry.header.visible) continue
            val node = time.call { source.visibleSnapshot(entry.node, entry.id, entry.parentId) }
                ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            headerFailure(time.call { source.header(entry.node) }, entry.header,
                StrictGenericPlanningResult.FailureStage.CONTENT_POST_READ_HEADER)?.let { return it }
            if (node.id != entry.id || node.parentId != entry.parentId || !node.isVisible)
                return changed(StrictGenericPlanningResult.FailureStage.CONTENT_DATA)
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
        var geometryChanged = false
        for (entry in entries) {
            headerFailure(time.call { source.header(entry.node) }, entry.header,
                StrictGenericPlanningResult.FailureStage.FINAL_HEADER)?.let { return it }
            if (time.call { source.childCount(entry.node) } != entry.childCount)
                return changed(StrictGenericPlanningResult.FailureStage.FINAL_COUNT)
            val knownChildren = children[entry.id].orEmpty()
            if (knownChildren.size != entry.childCount) return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            for (index in knownChildren.indices) {
                if (time.call { source.child(entry.node, index) } != knownChildren[index].node)
                    return changed(StrictGenericPlanningResult.FailureStage.FINAL_CHILD_ID)
            }
            // A refreshed node with identical structural identity can have
            // new text, roles, bounds or resource ID. Compare the final full
            // visible observation, never only the node/header or compressed label.
            if (entry.header.visible) {
                headerFailure(time.call { source.header(entry.node) }, entry.header,
                    StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_REFRESH)?.let { return it }
                val finalSnapshot = time.call { source.visibleSnapshot(entry.node, entry.id, entry.parentId) }
                headerFailure(time.call { source.header(entry.node) }, entry.header,
                    StrictGenericPlanningResult.FailureStage.FINAL_POST_READ_HEADER)?.let { return it }
                if (finalSnapshot == null)
                    return changed(StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_MISSING)
                val original = originalSnapshots[entry.id]
                if (finalSnapshot != original) {
                    // A narrow opt-in read-only qualification. All subsequent
                    // nodes must still pass the complete final reproof. No
                    // unstable frame can ever become Ready.
                    if (!qualifyGeometryRetry || original == null || !StrictGenericGeometryRetry.onlyBoundsChanged(original, finalSnapshot))
                        return changed(StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA)
                    geometryChanged = true
                }
            }
        }
        if (time.call { source.currentWindow() } != expected)
            return changed(StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_GUARD)
        time.check()
        if (SensitiveScreenGuard.hasSensitivePlanningContent(snapshots))
            return unavailable(StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
        time.check()
        fun witness(): StrictGenericGeometryWitness? {
            if (!qualifyGeometryRetry) return null
            val members = entries.map { entry ->
                time.check()
                StrictGenericGeometryWitness.Member(entry.id, entry.parentId, entry.childIndex, entry.childCount,
                    entry.header, originalSnapshots[entry.id]?.copy(left = 0, top = 0, right = 0, bottom = 0), entry.node)
            }
            time.check()
            val bounds = entries.map { entry ->
                time.check()
                originalSnapshots[entry.id]?.let {
                    StrictGenericGeometryWitness.Bounds(it.left, it.top, it.right, it.bottom)
                }
            }
            time.check()
            return StrictGenericGeometryWitness(expected, members, bounds)
        }
        if (geometryChanged) {
            val proved = witness()
            if (time.call { source.currentWindow() } != expected)
                return changed(StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_RETURN)
            return StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.WINDOW_CHANGED,
                StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA, geometryRetryEligible = true), proved)
        }
        // Capture all visible raw recognition nodes before role downgrade,
        // folding, deduplication or the offered-element cap. The ordinary
        // strict observer does not allocate this detailed-only inventory.
        val recognitionInventory = if (captureOrigins) snapshots.map { node ->
            time.check()
            val entry = byId[node.id] ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            StrictGenericVisibleRecognitionNode(node.id, node, entry.header)
        } else emptyList()
        val offeredNodes = snapshots.map { node ->
            if (byId[node.id]?.header?.enabled == true) node
            else node.copy(isClickable = false, isEditable = false, isScrollable = false,
                isCheckable = false, canScrollForward = false, canScrollBackward = false)
        }
        val keywords = goal.split(Regex("\\s+")).filter { it.length >= 2 }
        val origins = if (captureOrigins) TreeCompressor.compressWithOrigins(offeredNodes, keywords,
            viewportHeight, TreeCompressor.MAX_AGENT_ELEMENTS) else null
        val compact = origins?.offered?.map { it.element } ?: TreeCompressor.compress(offeredNodes, keywords,
            viewportHeight, TreeCompressor.MAX_AGENT_ELEMENTS)
        time.check()
        if (compact.isEmpty()) return unavailable(StrictGenericPlanningResult.Denial.NO_TARGETS)

        // Only the detailed local path reconstructs raw child paths and
        // attaches handles to all pre-dedup candidates, including omitted peers.
        val bindings = origins?.preDedup?.map { candidate ->
            time.check()
            val entry = byId[candidate.sourceId] ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            val snapshot = originalSnapshots[candidate.sourceId]
                ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            val reversedPath = mutableListOf<Int>()
            var cursor = entry
            while (cursor.parentId != -1) {
                if (cursor.childIndex < 0 || reversedPath.size >= IndexedTreeLimits.MAX_DEPTH)
                    return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
                reversedPath.add(cursor.childIndex)
                cursor = byId[cursor.parentId] ?: return unavailable(StrictGenericPlanningResult.Denial.TREE_INCOMPLETE)
            }
            StrictGenericRawBinding(candidate.sourceId, snapshot, entry.header, candidate.element,
                Collections.unmodifiableList(ArrayList(reversedPath.asReversed())), entry.node)
        }.orEmpty()
        val offeredSourceIds = origins?.offered?.associate { it.element.index to it.sourceId }.orEmpty()
        val proved = witness()
        if (time.call { source.currentWindow() } != expected)
            return changed(StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_RETURN)
        return StrictGenericDetailedResult.Ready(
            IndexedPlanningWindow(expected.packageName, expected.windowId, expected.orientation,
                Collections.unmodifiableList(ArrayList(compact))),
            if (captureOrigins) Collections.unmodifiableList(ArrayList(bindings)) else emptyList(),
            if (captureOrigins) Collections.unmodifiableMap(LinkedHashMap(offeredSourceIds)) else emptyMap(),
            if (captureOrigins) Collections.unmodifiableList(ArrayList(recognitionInventory)) else emptyList(),
            proved
        )
    }
}
