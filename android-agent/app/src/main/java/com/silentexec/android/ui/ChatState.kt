package com.silentexec.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.UUID

@Serializable
enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM_ERROR
}

@Serializable
data class ChatTelemetry(
    val tokensPerSec: Double,
    val ttftSec: Double,
    val tokenCount: Int,
    val freeRamGb: String,
    val engineLabel: String
) {
    fun formatBadge(): String {
        val tokSec = String.format(Locale.US, "%.1f", tokensPerSec)
        val ttft = String.format(Locale.US, "%.1f", ttftSec)
        return "⚡ $tokSec tok/s · TTFT ${ttft}s · $tokenCount tokens · Free RAM: $freeRamGb · Engine: $engineLabel"
    }
}

@Serializable
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: ChatRole,
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val telemetry: ChatTelemetry? = null,
    val isStreaming: Boolean = false
)

@Serializable
data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New Chat",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList()
)

object ChatHistoryStore {
    private const val FILE_NAME = "chat_sessions.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun loadSessions(context: Context?): List<ChatSession> {
        if (context == null) return emptyList()
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText()
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<ChatSession>>(raw)
        }.getOrDefault(emptyList())
    }

    fun saveSessions(context: Context?, sessions: List<ChatSession>) {
        if (context == null) return
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val cleaned = sessions.take(30).map { session ->
                session.copy(
                    messages = session.messages.map { it.copy(isStreaming = false) }
                )
            }
            file.writeText(json.encodeToString(cleaned))
        }
    }
}

class ChatUiState {
    var activeSessionId by mutableStateOf(UUID.randomUUID().toString())
    val sessions = mutableStateListOf<ChatSession>()
    val messages = mutableStateListOf<ChatMessage>()
    var composerText by mutableStateOf("")
    var isStreaming by mutableStateOf(false)
    var showSessionSwitcher by mutableStateOf(false)
}
