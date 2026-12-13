package com.silentexec.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.TraceItem
import com.silentexec.android.ui.displayLabel
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors

/**
 * Inline animated Live Agent Mission Card rendered inside the unified Chat-First stream
 * whenever Agent mode is active or has trace items.
 */
@Composable
fun LiveAgentMissionCard(
    agentState: AgentUiState,
    onStopAgent: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ar = agentState.isArabic
    val goalText = agentState.traceItems.filterIsInstance<TraceItem.UserGoal>().lastOrNull()?.text ?: ""
    if (goalText.isBlank() && !agentState.isRunning && agentState.traceItems.isEmpty()) return

    val currentRun = agentState.traceItems.drop(agentState.traceItems.indexOfLast { it is TraceItem.UserGoal } + 1)
    val reasons = currentRun.filterIsInstance<TraceItem.Reasoning>()
    val results = currentRun.filterIsInstance<TraceItem.ActionResult>()
    val summary = currentRun.filterIsInstance<TraceItem.Summary>().lastOrNull()
    val errorItem = currentRun.filterIsInstance<TraceItem.Error>().lastOrNull()

    val totalSteps = maxOf(reasons.size, agentState.planSteps.size, 1)
    val doneSteps = results.count { it.success }
    val rawProgress = (doneSteps.toFloat() / totalSteps).coerceIn(0.08f, 0.95f)
    val animatedProgress by animateFloatAsState(targetValue = rawProgress, label = "mission_progress")

    var expandedDetails by remember { mutableStateOf(false) }

    Surface(
        shape = DesignTokens.CardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.outline),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header: Mission title + Stop button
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
                        modifier = Modifier.size(18.dp)
                    )
                    Column {
                        Text(
                            text = if (ar) "مهمة الوكيل" else "Agent Mission",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (goalText.isNotBlank()) {
                            Text(
                                text = goalText,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
                if (agentState.isRunning) {
                    Surface(
                        onClick = onStopAgent,
                        shape = RoundedCornerShape(10.dp),
                        color = SilentExecColors.Error.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, SilentExecColors.Error.copy(alpha = 0.45f)),
                        modifier = Modifier.springPressScale()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = if (ar) "إيقاف" else "Stop",
                                tint = SilentExecColors.Error,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (ar) "إيقاف" else "Stop",
                                style = MaterialTheme.typography.labelSmall,
                                color = SilentExecColors.Error,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            if (agentState.isRunning) {
                // Live progress bar
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = if (errorItem != null) SilentExecColors.Error else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            // Live step-by-step table
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                reasons.forEachIndexed { idx, r ->
                    val res = results.firstOrNull { it.step == r.step }
                    val isCurrent = agentState.isRunning && res == null && idx == reasons.lastIndex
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
                        res != null && res.success -> SilentExecColors.Success
                        res != null && !res.success -> SilentExecColors.Error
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
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "${r.actionWire}(${r.target.ifBlank { "…" }})",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (res != null) {
                            Text(
                                text = if (simulated) (if (ar) "محاكاة" else "Preview") else if (res.success) "✓" else "✕",
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor
                            )
                        }
                    }
                    AnimatedVisibility(visible = expandedDetails) {
                        Column(
                            modifier = Modifier.padding(start = 23.dp, top = 2.dp, bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = r.thought,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (res != null) {
                                Text(
                                    text = res.message,
                                    style = MaterialTheme.typography.labelSmall,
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
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium
                )
            } else if (errorItem != null) {
                Text(
                    text = errorItem.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = SilentExecColors.Error
                )
            }

            if (reasons.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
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
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Icon(
                        imageVector = if (expandedDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
