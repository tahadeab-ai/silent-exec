package com.silentexec.android.ui

import com.silentexec.android.core.PersistedTaskState

/** The saved navigation tab is independent from the editable composer's route. */
internal fun restoredNavigationTab(savedTabName: String?, savedAgentMode: Boolean?): AgentTab? =
    AgentTab.entries.firstOrNull { it.name == savedTabName }
        ?: savedAgentMode?.let { if (it) AgentTab.AGENT else AgentTab.CHAT }

/** Only the exact current persisted task and its original goal may resume. */
internal fun isCurrentResumeGoal(goal: String, requested: PersistedTaskState,
                                 current: PersistedTaskState?): Boolean =
    current != null && requested == current && goal == current.goal && goal.isNotBlank()

/** A transient launch payload; accepted text belongs to the editable composer. */
internal data class IncomingDraft(val text: String, val command: Boolean)

// Shared UTF-16 code-unit budget for all writes into the saved composer.
// Keep accepted shares well below the Binder transaction limit; never truncate
// an existing user draft or persist a separate raw incoming payload.
internal const val MAX_COMPOSER_CHARS = 65_536
internal const val MAX_INCOMING_DRAFT_CHARS = MAX_COMPOSER_CHARS

internal fun incomingDraftWouldExceedLimit(current: String, draft: IncomingDraft?): Boolean {
    if (draft == null || draft.text.isBlank() || (draft.command && current.isNotBlank())) return false
    val retainedLength = if (current.isBlank()) 0L else current.length.toLong() + 2L
    return retainedLength + draft.text.length > MAX_INCOMING_DRAFT_CHARS
}

/** Mirrors appendVoiceDraft's trim/spacing without constructing an oversized merged string. */
internal fun voiceDraftWouldExceedLimit(current: String, transcript: String): Boolean {
    val first = transcript.indexOfFirst { !it.isWhitespace() }
    if (first < 0) return false
    val last = transcript.indexOfLast { !it.isWhitespace() }
    val retained = if (current.isBlank()) 0L else current.trimEnd().length.toLong() + 1L
    return retained + (last.toLong() - first + 1L) > MAX_COMPOSER_CHARS
}

/** A generic share must be accepted separately when it could change an existing request. */
internal fun requiresIncomingReview(current: String, draft: IncomingDraft, routeBusy: Boolean): Boolean =
    !draft.command && (current.isNotBlank() || routeBusy)

/** The incoming text stays editable; a floating command never replaces a draft. */
internal fun mergeIncomingDraft(current: String, draft: IncomingDraft?): String? {
    if (draft == null || draft.text.isBlank()) return null
    if (draft.command && current.isNotBlank()) return null
    if (incomingDraftWouldExceedLimit(current, draft)) return null
    return if (current.isBlank()) draft.text else "$current\n\n${draft.text}"
}

internal class PendingIncomingDraft {
    private var initialOffered = false
    var initialHandled = false
        private set
    private var pending: IncomingDraft? = null
    var review: IncomingDraft? = null
        private set
    private var reviewRestoreAttempted = false

    fun restoreReviewOnce(text: String?) {
        if (reviewRestoreAttempted) return
        reviewRestoreAttempted = true
        if (review == null && !text.isNullOrBlank()) offerReview(IncomingDraft(text, command = false))
    }

    fun offerReview(draft: IncomingDraft): Boolean {
        if (review != null || draft.command || draft.text.isBlank() || draft.text.length > MAX_INCOMING_DRAFT_CHARS) return false
        review = draft
        return true
    }

    fun ignoreReview(expected: IncomingDraft): Boolean {
        if (review !== expected) return false
        review = null
        return true
    }

    fun acceptReview(expected: IncomingDraft, current: String, write: (String) -> Boolean): Boolean {
        if (review !== expected) return false
        val merged = mergeIncomingDraft(current, expected) ?: return false
        if (!write(merged)) return false
        review = null
        return true
    }

    fun offerInitial(restoredHandled: Boolean = false, read: () -> IncomingDraft?) {
        if (initialOffered) return
        initialOffered = true
        if (restoredHandled) {
            initialHandled = true
            return
        }
        offer(read())
    }

    // Called only after the chosen launch draft has been applied or deliberately
    // ignored. This local state transition does not require runtime admission.
    fun markInitialHandled() {
        check(initialOffered)
        initialHandled = true
    }

    fun offer(draft: IncomingDraft?) {
        if (draft == null || draft.text.isBlank()) return
        // Initial delivery is transient and consumed synchronously. Keep the
        // deterministic slot behavior for any caller before consumption.
        if (!draft.command || pending == null) pending = draft
    }

    fun take(): IncomingDraft? = pending.also { pending = null }
    fun clear() { pending = null; review = null }
}
