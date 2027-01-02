package com.silentexec.android.ui

/** Ephemeral immutable draft identity. Never saved or transferred outside the Activity. */
internal class VoiceDraftScope private constructor(
    private val sessionId: String,
    private val draftScopeId: String,
    private val draft: String,
    private val mutationRevision: Long,
    private val attachmentCount: Int,
) {
    fun matches(current: VoiceDraftScope): Boolean =
        sessionId == current.sessionId && draftScopeId == current.draftScopeId &&
            draft == current.draft && mutationRevision == current.mutationRevision &&
            attachmentCount == current.attachmentCount

    companion object {
        fun from(chat: ChatUiState, destination: AgentTab, mutationRevision: Long): VoiceDraftScope? {
            if (destination != AgentTab.CHAT || chat.isAgentMode || chat.requiresComposerModeReview ||
                !chat.historyLoaded || chat.historyInteractionBlocked || chat.isStreaming ||
                mutationRevision == Long.MAX_VALUE) return null
            return VoiceDraftScope(
                chat.activeSessionId, chat.attachmentDraftScopeId, chat.composerText,
                mutationRevision, chat.pendingAttachments.size,
            )
        }
    }
}

/** One overlay's draft ownership, in addition to the controller's capture callback token. */
internal class VoiceDraftFence {
    private var origin: VoiceDraftScope? = null
    private var originIdentity: Any? = null
    var isForeground: Boolean = false
        private set

    fun enterForeground() { isForeground = true }

    fun leaveForeground() {
        isForeground = false
        revoke()
    }

    fun arm(scope: VoiceDraftScope?): Boolean {
        if (!isForeground || scope == null || origin != null) return false
        origin = scope
        originIdentity = Any()
        return true
    }

    /** Read-only exact origin proof for the current overlay, without consuming the transcript. */
    fun currentOrigin(current: VoiceDraftScope?): Any? {
        val expected = origin ?: return null
        return originIdentity.takeIf { isForeground && current != null && expected.matches(current) }
    }

    /** Consume even on refusal; never retain a stale draft for a later callback. */
    fun consume(current: VoiceDraftScope?, overlayOpen: Boolean): Boolean {
        val expected = origin
        revoke()
        return isForeground && overlayOpen && expected != null && current != null && expected.matches(current)
    }

    fun revoke() {
        origin = null
        originIdentity = null
    }
}

/** The mic belongs to the rendered Chat destination, not whichever screen a delayed click finds. */
internal fun canRequestRenderedVoiceDraft(
    chat: ChatUiState,
    renderedDestination: AgentTab,
    renderedSessionId: String,
    renderedAttachmentScope: String,
    currentDestination: AgentTab,
): Boolean = renderedDestination == AgentTab.CHAT &&
    chat.matchesConversationDestination(renderedDestination, currentDestination, renderedSessionId) &&
    chat.ownsAttachmentDraftScope(renderedAttachmentScope) &&
    chat.historyLoaded && !chat.isStreaming

internal fun renderedVoiceDraftRequest(
    chat: ChatUiState,
    renderedDestination: AgentTab,
    renderedSessionId: String,
    renderedAttachmentScope: String,
    currentDestination: () -> AgentTab,
    request: () -> Unit,
): () -> Unit = {
    if (canRequestRenderedVoiceDraft(
            chat, renderedDestination, renderedSessionId, renderedAttachmentScope, currentDestination(),
        )) request()
}
