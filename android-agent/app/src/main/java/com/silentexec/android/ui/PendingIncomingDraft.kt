package com.silentexec.android.ui

/** A single editable draft, retained only in the waiting Activity's VM memory. */
internal data class IncomingDraft(val text: String, val command: Boolean)

internal class PendingIncomingDraft {
    private var initialOffered = false
    private var pending: IncomingDraft? = null

    fun offerInitial(draft: IncomingDraft?) {
        if (initialOffered) return
        initialOffered = true
        offer(draft)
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
