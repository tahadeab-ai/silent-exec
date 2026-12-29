package com.silentexec.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.theme.DesignTokens

@Composable
internal fun AgentWorkspaceHeader(
    isArabic: Boolean,
    onOpenHistory: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = DesignTokens.SpacingSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onOpenHistory, modifier = Modifier.size(DesignTokens.MinimumTouchTarget)) {
                Icon(Icons.Default.Menu, if (isArabic) "سجل الجلسات" else "Session history",
                    modifier = Modifier.size(DesignTokens.IconSize))
            }
            Text(if (isArabic) "وكيل SilentExec" else "SilentExec Agent",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(DesignTokens.MinimumTouchTarget)) {
                Icon(Icons.Default.Settings, if (isArabic) "الإعدادات" else "Settings",
                    modifier = Modifier.size(DesignTokens.IconSize))
            }
        }
    }
}

private fun executionLabel(mode: ExecutionMode, ar: Boolean): String = when (mode) {
    ExecutionMode.DRY_RUN -> if (ar) "معاينة" else "Preview"
    ExecutionMode.INTERACTIVE -> if (ar) "تفاعلي" else "Interactive"
    ExecutionMode.SILENT -> if (ar) "تلقائي" else "Automatic"
}

/**
 * Agent-only presentation. No actions are executed by rendering, changing tabs,
 * choosing suggestions, or changing model/language. Start invokes the same
 * reviewed composer admission as the keyboard and Send action.
 */
@Composable
internal fun AgentWorkspaceDashboard(
    state: AgentUiState,
    ownSessionRunning: Boolean,
    hasMission: Boolean,
    startEnabled: Boolean,
    controlsEnabled: Boolean,
    suggestionsEnabled: Boolean,
    onOpenModel: () -> Unit,
    onOpenPermissions: () -> Unit,
    onSetExecutionMode: (ExecutionMode) -> Unit,
    onSetLanguage: (Boolean) -> Unit,
    onStart: () -> Unit,
    onSuggestion: (String) -> Unit,
    showStart: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    val ready = state.accessibilityEnabled
    val preview = state.executionMode == ExecutionMode.DRY_RUN
    val status = workspaceStatus(state, ownSessionRunning, hasMission)
    val accent = if (!ready && !preview && !state.isRunning) colors.tertiary else colors.primary
    val titleStyle = MaterialTheme.typography.titleLarge
    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = colors.surface,
            border = BorderStroke(1.dp, colors.outline.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.background(
                    Brush.verticalGradient(listOf(
                        colors.primaryContainer.copy(alpha = 0.50f),
                        colors.surface,
                        colors.secondaryContainer.copy(alpha = 0.28f)
                    ))
                ).padding(DesignTokens.SpacingMd),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
            ) {
                Box(
                    modifier = Modifier.size(if (hasMission || state.isRunning) 64.dp else 104.dp)
                        .background(accent.copy(alpha = 0.10f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier.size(if (hasMission || state.isRunning) 48.dp else 80.dp)
                            .background(Brush.radialGradient(listOf(
                                colors.surface, accent.copy(alpha = 0.27f), accent.copy(alpha = 0.66f)
                            )), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = colors.onSurface,
                            modifier = Modifier.size(if (hasMission || state.isRunning) 22.dp else 34.dp))
                    }
                }
                Text(status, style = titleStyle, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Text(
                    workspaceInferenceLabel(state),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.Center
                )
                AgentWorkspaceModelSelector(state, controlsEnabled, compactLabel = false, onOpenModel = onOpenModel)
                AgentWorkspaceModeLanguageSelectors(state, controlsEnabled, onSetExecutionMode, onSetLanguage)
                AgentWorkspaceActionControls(state, startEnabled, onStart, onOpenPermissions, showStart)
            }
        }
        AgentWorkspaceSuggestions(state, suggestionsEnabled, onSuggestion)
    }
}

private fun workspaceStatus(state: AgentUiState, ownSessionRunning: Boolean, hasMission: Boolean): String {
    val ar = state.isArabic
    val ready = state.accessibilityEnabled
    val preview = state.executionMode == ExecutionMode.DRY_RUN
    return when {
        ownSessionRunning -> if (ar) "المهمة قيد التنفيذ" else "Task running"
        state.isRunning -> if (ar) "مهمة تعمل في جلسة أخرى" else "Task running in another session"
        hasMission -> if (ar) "نتيجة المهمة أدناه" else "Mission details below"
        preview -> if (ar) "وضع المعاينة" else "Preview mode"
        !ready -> if (ar) "فعّل صلاحية التحكم" else "Screen permission needed"
        else -> if (ar) "جاهز لاستقبال أمرك" else "Ready for your command"
    }
}

private fun workspaceInferenceLabel(state: AgentUiState): String =
    if (state.inferenceSource == InferenceSource.OFFLINE) {
        if (state.isArabic) "مصدر الاستدلال: الجهاز" else "Inference: on-device"
    } else {
        if (state.isArabic) "مصدر استدلال غير محلي" else "Inference: not on-device"
    }

/**
 * Present the visible label and its action as one Android accessibility
 * button. A nested Material text node otherwise leaves the action-bearing
 * ancestor without the Button class on Compose 1.7.5.
 */
@Composable
private fun WorkspaceControl(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    content: @Composable RowScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val shape = ButtonDefaults.shape
    val container = if (filled) {
        if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.12f)
    } else Color.Transparent
    val foreground = if (!enabled) colors.onSurface.copy(alpha = 0.38f)
        else if (filled) colors.onPrimary else colors.primary
    Box(
        modifier = modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                if (!enabled) disabled()
            }
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = container,
            contentColor = foreground,
            border = if (filled) null else BorderStroke(
                DesignTokens.HairlineBorder,
                if (enabled) colors.outline else colors.onSurface.copy(alpha = 0.12f)
            )
        ) {
            Row(
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                    .padding(ButtonDefaults.ContentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                content = content
            )
        }
    }
}

@Composable
internal fun AgentWorkspaceModelSelector(
    state: AgentUiState,
    controlsEnabled: Boolean,
    compactLabel: Boolean,
    onOpenModel: () -> Unit
) {
    val ar = state.isArabic
    val label = state.activeProviderLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" }
    WorkspaceControl(
        label = label,
        onClick = onOpenModel,
        enabled = controlsEnabled,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f), maxLines = if (compactLabel) 1 else 2, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Default.ExpandMore, contentDescription = null,
            modifier = Modifier.size(DesignTokens.IconSize))
    }
}

@Composable
internal fun AgentWorkspaceModeLanguageSelectors(
    state: AgentUiState,
    controlsEnabled: Boolean,
    onSetExecutionMode: (ExecutionMode) -> Unit,
    onSetLanguage: (Boolean) -> Unit
) {
    val ar = state.isArabic
    var showModes by remember { mutableStateOf(false) }
    var showLanguage by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)) {
        Box(Modifier.weight(1f)) {
            val label = executionLabel(state.executionMode, ar)
            WorkspaceControl(label = label, onClick = { showModes = true }, enabled = controlsEnabled,
                modifier = Modifier.fillMaxWidth()) {
                Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ExpandMore, contentDescription = null,
                    modifier = Modifier.size(DesignTokens.IconSize))
            }
            DropdownMenu(expanded = showModes, onDismissRequest = { showModes = false }) {
                ExecutionMode.values().forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(executionLabel(mode, ar)) },
                        trailingIcon = {
                            if (state.executionMode == mode) Icon(Icons.Default.Check,
                                if (ar) "محدد" else "Selected")
                        },
                        onClick = { showModes = false; onSetExecutionMode(mode) }
                    )
                }
            }
        }
        Box(Modifier.weight(1f)) {
            val label = if (ar) "العربية" else "English"
            WorkspaceControl(label = label, onClick = { showLanguage = true }, enabled = controlsEnabled,
                modifier = Modifier.fillMaxWidth()) {
                Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ExpandMore, contentDescription = null,
                    modifier = Modifier.size(DesignTokens.IconSize))
            }
            DropdownMenu(expanded = showLanguage, onDismissRequest = { showLanguage = false }) {
                DropdownMenuItem(text = { Text("العربية") }, onClick = {
                    showLanguage = false; onSetLanguage(true)
                })
                DropdownMenuItem(text = { Text("English") }, onClick = {
                    showLanguage = false; onSetLanguage(false)
                })
            }
        }
    }
}

@Composable
private fun AgentWorkspaceActionControls(
    state: AgentUiState,
    startEnabled: Boolean,
    onStart: () -> Unit,
    onOpenPermissions: () -> Unit,
    showStart: Boolean = true
) {
    val ar = state.isArabic
    val ready = state.accessibilityEnabled
    val preview = state.executionMode == ExecutionMode.DRY_RUN
    if (!state.isRunning) {
        if (showStart) {
            val label = if (ar) "بدء المهمة" else "Start task"
            WorkspaceControl(label = label, onClick = onStart, enabled = startEnabled,
                modifier = Modifier.fillMaxWidth(), filled = true) {
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (!ready && !preview) {
            OutlinedButton(onClick = onOpenPermissions,
                modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)) {
                Text(if (ar) "إدارة الصلاحيات" else "Manage permissions")
            }
        }
    }
}

/**
 * The decorative idle orb is not useful in a short measured viewport.
 * Selectors are separate lazy items ahead of this truthful compact status.
 * On short screens the composer supplies the same Start admission, so this
 * status card omits the redundant off-fold Start while retaining permissions.
 */
@Composable
internal fun AgentWorkspaceCompactStatus(
    state: AgentUiState,
    ownSessionRunning: Boolean,
    hasMission: Boolean,
    showStart: Boolean,
    startEnabled: Boolean,
    onStart: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DesignTokens.CardShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    ) {
        Column(
            modifier = Modifier.padding(DesignTokens.SpacingSm),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
        ) {
            Text(
                workspaceStatus(state, ownSessionRunning, hasMission),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
            Text(
                workspaceInferenceLabel(state),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            AgentWorkspaceActionControls(state, startEnabled, onStart, onOpenPermissions, showStart)
        }
    }
}

@Composable
internal fun AgentWorkspaceSuggestions(
    state: AgentUiState,
    suggestionsEnabled: Boolean,
    onSuggestion: (String) -> Unit
) {
    val ar = state.isArabic
    if (!state.isRunning) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
        ) {
            val prompts = if (ar) listOf("افتح YouTube", "افتح الإعدادات")
                else listOf("Open YouTube", "Open Settings")
            prompts.forEach { prompt ->
                OutlinedButton(onClick = { onSuggestion(prompt) }, enabled = suggestionsEnabled,
                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)) {
                    Text(prompt)
                }
            }
        }
    }
}
