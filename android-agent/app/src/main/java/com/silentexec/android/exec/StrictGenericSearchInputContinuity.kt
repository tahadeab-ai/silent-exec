package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.NodeKey
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure comparison and one-use custody for a newly verified search field.
 * Not a platform capability, settlement or user approval: only the actual
 * driver can wrap this in its private verified-marker continuation.
 * Keeps an ephemeral value snapshot and the single field handle; no query
 * payload, persistence, logging, or alternate target selection.
 */
internal class StrictGenericSearchInputContinuity<N : Any> private constructor(
    private val marker: StrictGenericSearchEntryMarker,
    internal val clickReceipt: AttemptReceipt,
    frame: StrictGenericDetailedResult.Ready<N>,
    field: StrictGenericRawBinding<N>,
    val offeredId: Int,
    private val nowNanos: () -> Long,
    private val capturedAt: Long
) {
    private val window = frame.planningWindow.copy(elements = frame.planningWindow.elements.map { it.copy() })
    private val inventory = frame.visibleRecognitionInventory.toList()
    private val offeredSourceIds = frame.offeredSourceIds.toMap()
    private val field = StrictGenericRawBinding(field.sourceId, field.rawSnapshot, field.header,
        field.candidate, field.childPath.toList(), field.handle)
    private val key = NodeKey(field.candidate.copy(index = 0))
    private val consumed = AtomicBoolean(false)

    // Short independent lifetime; caller must still prove continuous owner/
    // consent/checkpoint at logical admission and perform final live reproof.
    internal fun isLive(): Boolean = runCatching {
        val elapsed = nowNanos() - capturedAt
        elapsed in 0L until LIMIT_NANOS &&
            clickReceipt.ticket.ownsReceipt(clickReceipt) && clickReceipt.wasBegun() &&
            clickReceipt.wasDirectConsumed()
    }.getOrDefault(false)

    internal fun matchesFresh(frame: StrictGenericDetailedResult.Ready<N>): Boolean {
        if (!isLive() || frame.planningWindow != window ||
            frame.offeredSourceIds != offeredSourceIds ||
            frame.visibleRecognitionInventory != inventory) return false
        val current = marker.findAfterField(frame) { true } ?: return false
        return current.sourceId == field.sourceId && current.childPath == field.childPath &&
            current.rawSnapshot == field.rawSnapshot && current.header == field.header &&
            current.candidate == field.candidate && current.handle == field.handle &&
            frame.offeredSourceIds[offeredId] == current.sourceId &&
            NodeKey(current.candidate.copy(index = 0)) == key
    }

    /** Any attempted handoff, even a denial, consumes this continuation. */
    internal fun consume(frame: StrictGenericDetailedResult.Ready<N>, ticket: Ticket,
                         cancelled: () -> Boolean): Boolean {
        if (!consumed.compareAndSet(false, true)) return false
        return runCatching {
            !cancelled() && ticket.kind == Kind.TYPE && ticket.expectedClickMarker == null &&
                ticket.offeredId == offeredId && ticket.nodeKey == key &&
                ticket.planned == window && matchesFresh(frame) && !cancelled()
        }.getOrDefault(false)
    }

    override fun toString() = "StrictGenericSearchInputContinuity([redacted])"

    companion object {
        private const val LIMIT_NANOS = 10_000_000_000L

        /**
         * Comparison source only. The Android caller independently re-proves
         * ACTION_SET_TEXT and holds the private token until actual runner
         * verification; this factory alone cannot authorize TYPE.
         */
        internal fun <N : Any> capture(
            marker: StrictGenericSearchEntryMarker,
            receipt: AttemptReceipt,
            frame: StrictGenericDetailedResult.Ready<N>,
            verifiedField: StrictGenericRawBinding<N>,
            nowNanos: () -> Long = { System.nanoTime() }
        ): StrictGenericSearchInputContinuity<N>? {
            if (!marker.matchesTicket(receipt.ticket) || !receipt.ticket.ownsReceipt(receipt) ||
                !receipt.wasBegun() || !receipt.wasDirectConsumed() ||
                marker.findAfterField(frame) { it === verifiedField } !== verifiedField) return null
            val offeredId = frame.offeredSourceIds.entries.singleOrNull {
                it.value == verifiedField.sourceId
            }?.key ?: return null
            val capturedAt = runCatching { nowNanos() }.getOrNull() ?: return null
            return StrictGenericSearchInputContinuity(marker, receipt, frame, verifiedField, offeredId,
                nowNanos, capturedAt)
        }
    }
}
