package com.silentexec.android.ui

/** A transient launch payload; accepted text belongs to the editable composer. */
internal data class IncomingDraft(val text: String, val command: Boolean)

// UTF-16 code-unit budget for accepting external text into the saved composer.
// Keep accepted shares well below the Binder transaction limit; never truncate
// an existing user draft or persist a separate raw incoming payload.
internal const val MAX_INCOMING_DRAFT_CHARS = 65_536

internal fun incomingDraftWouldExceedLimit(current: String, draft: IncomingDraft?): Boolean {
    if (draft == null || draft.text.isBlank() || (draft.command && current.isNotBlank())) return false
    val retainedLength = if (current.isBlank()) 0L else current.length.toLong() + 2L
    return retainedLength + draft.text.length > MAX_INCOMING_DRAFT_CHARS
}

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
    fun clear() { pending = null }
}
