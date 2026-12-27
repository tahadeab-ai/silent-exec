package com.silentexec.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.TraceItem
import com.silentexec.android.ui.displayLabel
import com.silentexec.android.ui.theme.DesignTokens

/**
 * Inline animated Live Agent Mission Card rendered inside the unified Chat-First stream
 * whenever Agent mode is active or has trace items.
 */
@Composable
fun LiveAgentMissionCard(
    agentState: AgentUiState,
    modifier: Modifier = Modifier,
    isRunningForThisSession: Boolean = agentState.isRunning &&
        (agentState.runningSessionId == null || agentState.runningSessionId == agentState.activeSessionId)
) {
    val ar = agentState.isArabic
    val goalText = agentState.traceItems.filterIsInstance<TraceItem.UserGoal>().lastOrNull()?.text ?: ""
    if (goalText.isBlank() && !isRunningForThisSession && agentState.traceItems.isEmpty()) return

    val currentRun = agentState.traceItems.drop(agentState.traceItems.indexOfLast { it is TraceItem.UserGoal } + 1)
    val reasons = currentRun.filterIsInstance<TraceItem.Reasoning>()
    val results = currentRun.filterIsInstance<TraceItem.ActionResult>()
    val summary = currentRun.filterIsInstance<TraceItem.Summary>().lastOrNull()
    val errorItem = currentRun.filterIsInstance<TraceItem.Error>().lastOrNull()

    var expandedDetails by remember { mutableStateOf(false) }

    Surface(
        shape = DesignTokens.CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Keep cancellation in the app bar and composer; the mission card explains the mode.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = if (ar) "مهمة الوكيل" else "Agent Mission",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (isRunningForThisSession) {
                    val status = when {
                        agentState.executionMode == ExecutionMode.DRY_RUN && ar -> "معاينة فقط"
                        agentState.executionMode == ExecutionMode.DRY_RUN -> "Preview only"
                        ar -> "قيد التنفيذ"
                        else -> "Running"
                    }
                    Text(
                        text = status,
                        modifier = Modifier.padding(start = 8.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (goalText.isNotBlank()) {
                Text(
                    text = goalText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (isRunningForThisSession) {
                Text(
                    text = missionPhaseLabel(agentState.currentPhase, agentState.activeTakeOverPrompt != null,
                        agentState.executionMode, ar),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )
                // The model can re-plan; an exact completion percentage is not known.
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = if (errorItem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            // Live step-by-step table
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                reasons.forEachIndexed { idx, r ->
                    val res = results.firstOrNull { it.step == r.step }
                    val isCurrent = isRunningForThisSession && res == null && idx == reasons.lastIndex
                    val simulated = res?.message?.startsWith("DRY_RUN") == true
                    val statusIcon = when {
                        simulated -> Icons.Default.RadioButtonUnchecked
                        res != null && res.success -> Icons.Default.CheckCircle
                        res != null && !res.success -> Icons.Default.ErrorOutline
                        isCurrent -> Icons.Default.Sync
                        else -> Icons.Default.RadioButtonUnchecked
                    }
                    val statusColor = when {
                        simulated -> MaterialTheme.colorScheme.tertiary
                        res != null && res.success -> MaterialTheme.colorScheme.primary
                        res != null && !res.success -> MaterialTheme.colorScheme.error
                        isCurrent -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "${r.actionWire}(${r.target.ifBlank { "…" }})",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (res != null) {
                            Text(
                                text = if (simulated) (if (ar) "محاكاة" else "Preview")
                                    else if (res.success) (if (ar) "تم" else "Done")
                                    else (if (ar) "تعذّر" else "Failed"),
                                style = MaterialTheme.typography.labelMedium,
                                color = statusColor
                            )
                        }
                    }
                    AnimatedVisibility(visible = expandedDetails) {
                        Column(
                            modifier = Modifier.padding(start = 28.dp, top = 2.dp, bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = r.thought,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (res != null) {
                                Text(
                                    text = res.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = statusColor
                                )
                            }
                        }
                    }
                }
            }

            if (summary != null) {
                Text(
                    text = summary.source.displayLabel(ar) + "\n" + summary.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium
                )
            } else if (errorItem != null) {
                Text(
                    text = errorItem.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (reasons.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = DesignTokens.MinimumTouchTarget)
                        .clickable { expandedDetails = !expandedDetails },
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (expandedDetails) {
                            if (ar) "إخفاء التفاصيل" else "Hide details"
                        } else {
                            if (ar) "عرض التفكير والتحقق" else "Reasoning & verification"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Icon(
                        imageVector = if (expandedDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/** Coarse actual runtime phase only; no query, model output, or action target. */
internal fun missionPhaseLabel(
    phase: AgentPhase?,
    awaitingDecision: Boolean,
    executionMode: ExecutionMode,
    isArabic: Boolean
): String {
    fun label(en: String, ar: String) = if (isArabic) ar else en
    if (awaitingDecision) return label("Waiting for your decision", "بانتظار قرارك")
    val preview = executionMode == ExecutionMode.DRY_RUN
    return when (phase) {
        AgentPhase.PREPARING -> label("Preparing task", "تهيئة المهمة")
        AgentPhase.CONTEXT_ADMISSION -> label("Preparing model context", "تهيئة سياق النموذج")
        AgentPhase.OBSERVING -> label("Reading screen", "قراءة الشاشة")
        AgentPhase.INFERENCE -> label("Thinking", "التفكير")
        AgentPhase.APPROVAL -> label("Checking permissions", "التحقق من الصلاحيات")
        AgentPhase.DISPATCH -> if (preview) label("Previewing action", "معاينة الإجراء") else label("Dispatching action", "إرسال الإجراء")
        AgentPhase.VERIFYING -> if (preview) label("Checking preview", "التحقق من المعاينة") else label("Checking action result", "التحقق من نتيجة الإجراء")
        AgentPhase.RESTORING -> label("Restoring chat context", "استعادة سياق المحادثة")
        null -> label("Working", "جارٍ العمل")
    }
}
