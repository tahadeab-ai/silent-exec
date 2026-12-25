package com.silentexec.android.ui

/** A single editable draft, retained only in the waiting Activity's VM memory. */
internal data class IncomingDraft(val text: String, val command: Boolean)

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

    // Called only after admission and the chosen draft has been applied (or
    // deliberately ignored by the existing command/composer rule).
    fun markInitialHandled() {
        check(initialOffered)
        initialHandled = true
    }

    fun offer(draft: IncomingDraft?) {
        if (draft == null || draft.text.isBlank()) return
        // Live handler fills a blank composer for commands, but replaces it
        // for shared text. Preserve the same ordering while ownership is pending.
        if (!draft.command || pending == null) pending = draft
    }

    fun take(): IncomingDraft? = pending.also { pending = null }
    fun clear() { pending = null }
}
