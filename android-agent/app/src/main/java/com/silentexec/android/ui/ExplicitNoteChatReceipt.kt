package com.silentexec.android.ui

/**
 * An explicit note command has a unique request/receipt pair in one chat.
 * Pending is an unconfirmed local-only status, not a successful tool output,
 * and is never replayed by history hydration.
 */
internal data class ExplicitNoteChatReceipt(
    val originSessionId: String,
    val user: ChatMessage,
    val pending: ChatMessage
) {
    private fun receiptIndex(sessionId: String, messages: List<ChatMessage>): Int {
        if (sessionId != originSessionId) return -1
        val index = messages.indexOfFirst { it.id == pending.id }
        return if (index > 0 && messages[index] == pending && messages[index - 1] == user) index else -1
    }

    fun owns(sessionId: String, messages: List<ChatMessage>): Boolean =
        receiptIndex(sessionId, messages) >= 0

    fun complete(
        sessionId: String, messages: List<ChatMessage>, text: String, succeeded: Boolean
    ): List<ChatMessage>? {
        val index = receiptIndex(sessionId, messages)
        if (index < 0) return null
        return messages.toMutableList().apply {
            this[index] = pending.copy(
                role = if (succeeded) ChatRole.ASSISTANT else ChatRole.SYSTEM_ERROR,
                content = text,
                usedSkills = if (succeeded) listOf("memory_notes") else emptyList(),
                localOnlyEvidence = true
            )
        }
    }

    companion object {
        fun create(sessionId: String, userText: String, ar: Boolean): ExplicitNoteChatReceipt =
            ExplicitNoteChatReceipt(
                sessionId,
                ChatMessage(role = ChatRole.USER, content = userText, localOnlyEvidence = true),
                ChatMessage(
                    role = ChatRole.SYSTEM_ERROR,
                    content = if (ar) "طلب الملاحظة قيد التنفيذ المحلي؛ النتيجة غير مؤكدة بعد. ابحث قبل إعادة الحفظ."
                        else "Local note request pending; its outcome is not confirmed yet. Search before retrying a save.",
                    localOnlyEvidence = true
                )
            )
    }
}
