package com.silentexec.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.ui.theme.DesignTokens

internal enum class ChatThinkingControlState {
    REQUEST_OFF, REQUEST_ON, MODEL_REQUIRES_THINKING, UNVERIFIED
}

/** Only expose the existing prompt request for curated compatible filenames. */
internal fun resolveChatThinkingControlState(
    source: InferenceSource, filename: String, requested: Boolean
): ChatThinkingControlState {
    if (source != InferenceSource.OFFLINE) return ChatThinkingControlState.UNVERIFIED
    if (ModelCatalog.isAraReasonGguf(filename)) return ChatThinkingControlState.MODEL_REQUIRES_THINKING
    val supported = ModelCatalog.ENTRIES.any { entry ->
        entry.runtimeType == ModelRuntimeType.LLAMA_CPP &&
            entry.id in setOf("qwen3.5-0.8b", "qwen3.5-2b", "qwen3.5-4b", "lfm3-1.7b") &&
            entry.filename.equals(filename.trim(), ignoreCase = true)
    }
    return when {
        !supported -> ChatThinkingControlState.UNVERIFIED
        requested -> ChatThinkingControlState.REQUEST_ON
        else -> ChatThinkingControlState.REQUEST_OFF
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ChatComposerThinkingButton(
    state: ChatThinkingControlState, enabled: Boolean, ar: Boolean, onToggle: () -> Unit
) {
    val checked = state == ChatThinkingControlState.REQUEST_ON ||
        state == ChatThinkingControlState.MODEL_REQUIRES_THINKING
    val description = when (state) {
        ChatThinkingControlState.REQUEST_OFF -> if (ar) "طلب التفكير متوقف" else "Thinking request off"
        ChatThinkingControlState.REQUEST_ON -> if (ar) "طلب التفكير مفعّل" else "Thinking requested"
        ChatThinkingControlState.MODEL_REQUIRES_THINKING ->
            if (ar) "مفعّل دائمًا لهذا النموذج" else "Always on for this model"
        ChatThinkingControlState.UNVERIFIED ->
            if (ar) "غير متحقق لهذا النموذج" else "Not verified for this model"
    }
    IconToggleButton(
        checked = checked,
        onCheckedChange = { onToggle() },
        enabled = enabled,
        modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
            .testTag("silentexec_chat_thinking")
            .semantics {
                testTagsAsResourceId = true
                contentDescription = if (ar) "طلب التفكير" else "Request thinking"
                stateDescription = description
            }
    ) {
        Box(
            modifier = Modifier.size(DesignTokens.ControlVisualSize)
                .clip(CircleShape)
                .background(if (checked) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Psychology,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = when {
                    checked -> MaterialTheme.colorScheme.onPrimaryContainer
                    enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                }
            )
        }
    }
}
