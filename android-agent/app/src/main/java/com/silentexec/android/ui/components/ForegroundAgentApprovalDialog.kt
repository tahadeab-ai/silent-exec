package com.silentexec.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.silentexec.android.ui.TakeOverPromptState

internal enum class ForegroundAgentDecision { APPROVE, TAKE_OVER, CANCEL }

/**
 * Foreground-only presentation of the existing pending action. It never owns
 * the action or its decision; the Activity checks the exact prompt and live owner
 * before forwarding a user click to the orchestrator's one-shot callback.
 */
@Composable
internal fun ForegroundAgentApprovalDialog(
    prompt: TakeOverPromptState,
    isArabic: Boolean,
    onDecision: (ForegroundAgentDecision) -> Unit
) {
    Dialog(
        onDismissRequest = { onDecision(ForegroundAgentDecision.CANCEL) },
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier.padding(16.dp).widthIn(max = 520.dp).fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(prompt.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (isArabic) "راجع الإجراء المطلوب قبل المتابعة." else "Review the requested action before continuing.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    prompt.reason,
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Button(
                    onClick = { onDecision(ForegroundAgentDecision.APPROVE) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (isArabic) "الموافقة على الإجراء" else "Approve action")
                }
                OutlinedButton(
                    onClick = { onDecision(ForegroundAgentDecision.TAKE_OVER) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (isArabic) "تولي التحكم" else "Take Over")
                }
                OutlinedButton(
                    onClick = { onDecision(ForegroundAgentDecision.CANCEL) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (isArabic) "إلغاء" else "Cancel", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
