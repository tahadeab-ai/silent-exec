package com.silentexec.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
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


/** Safety context is always visible next to the single Agent composer action. */
internal fun agentExecutionStatusText(state: AgentUiState): String {
    val ar = state.isArabic
    val preview = state.executionMode == ExecutionMode.DRY_RUN
    val mode = if (preview) {
        if (ar) "معاينة فقط" else "Preview only"
    } else executionLabel(state.executionMode, ar)
    val source = if (state.inferenceSource == InferenceSource.OFFLINE) {
        if (ar) "على الجهاز" else "On-device"
    } else {
        if (ar) "غير محلي" else "Not on-device"
    }
    val screen = when {
        state.accessibilityEnabled -> if (ar) "التحكم بالشاشة متصل" else "Screen control connected"
        preview -> if (ar) "التحكم بالشاشة متوقف" else "Screen control off"
        else -> if (ar) "يلزم تفعيل التحكم بالشاشة" else "Screen permission needed"
    }
    return "$mode · $source · $screen"
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AgentWorkspaceExecutionStatus(state: AgentUiState) {
    val permissionNeeded = !state.accessibilityEnabled && state.executionMode != ExecutionMode.DRY_RUN
    Text(
        text = agentExecutionStatusText(state),
        style = MaterialTheme.typography.bodySmall,
        color = if (permissionNeeded) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = DesignTokens.SpacingSm, vertical = DesignTokens.SpacingXs)
            .testTag("silentexec_agent_execution_status")
            .semantics { testTagsAsResourceId = true; liveRegion = LiveRegionMode.Polite }
    )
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
    accessibilityState: String? = null,
    content: @Composable RowScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val shape = DesignTokens.InnerControlShape
    val container = colors.surfaceContainerLow
    val foreground = if (!enabled) colors.onSurface.copy(alpha = 0.38f) else colors.onSurface
    Box(
        modifier = modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                accessibilityState?.let { stateDescription = it }
                if (!enabled) disabled()
            }
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = container,
            contentColor = foreground,
            border = null
        ) {
            Row(
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                    .padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingXs),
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


/** Flat, compact selector disclosure; no task action is dispatched here. */
@Composable
internal fun AgentWorkspaceDisclosure(
    label: String,
    expanded: Boolean,
    isArabic: Boolean,
    onToggle: () -> Unit
) {
    val disclosureState = if (expanded) {
        if (isArabic) "مفتوح" else "Expanded"
    } else {
        if (isArabic) "مغلق" else "Collapsed"
    }
    WorkspaceControl(label = label, enabled = true, onClick = onToggle,
        modifier = Modifier.fillMaxWidth(), accessibilityState = disclosureState) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(DesignTokens.IconSize))
    }
}

/** Free-form entry guidance; the pinned composer owns operative safety status. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AgentWorkspaceReadiness(
    state: AgentUiState,
    onOpenPermissions: () -> Unit,
    spacious: Boolean = false
) {
    val ar = state.isArabic
    val preview = state.executionMode == ExecutionMode.DRY_RUN
    val permissionNeeded = !state.accessibilityEnabled && !preview
    if (!spacious) {
        // Maintain the compact layout and its verified controls.
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = DesignTokens.SpacingMd),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
        ) {
            Text(if (ar) "اكتب مهمة للجهاز" else "Describe a task for your device",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface)
            if (permissionNeeded) {
                TextButton(onClick = onOpenPermissions,
                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)) {
                    Text(if (ar) "إدارة الصلاحيات" else "Manage permissions")
                }
            }
        }
        return
    }

    val colors = MaterialTheme.colorScheme
    // Do not announce "ready": the selected model or remote connection has
    // not yet been tested by the task admission path.
    val title = when {
        permissionNeeded -> if (ar) "يلزم التحكم بالشاشة" else "Screen access needed"
        preview -> if (ar) "عاين مهمتك" else "Preview your task"
        else -> if (ar) "ماذا تريد أن تفعل؟" else "What would you like to do?"
    }
    val detail = when {
        permissionNeeded -> if (ar) "فعّل التحكم بالشاشة، ثم صف المهمة التي تريد تنفيذها."
            else "Enable screen control, then describe the task you want to perform."
        preview -> if (ar) "اكتب مهمة لمعاينتها دون تنفيذ الإجراءات."
            else "Describe a task to preview without executing its actions."
        else -> if (ar) "التحكم بالشاشة متصل. اكتب مهمة في الأسفل."
            else "Screen control is connected. Describe a task below."
    }
    val accent = if (permissionNeeded) colors.tertiary else colors.primary
    val container = if (permissionNeeded) colors.tertiaryContainer else colors.primaryContainer
    val foreground = if (permissionNeeded) colors.onTertiaryContainer else colors.onPrimaryContainer
    Column(
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingLg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
    ) {
        // A small, static state mark is not an action or an animation. Its
        // textual sibling conveys the same status for screen readers.
        Surface(
            modifier = Modifier.size(88.dp),
            shape = CircleShape,
            color = accent.copy(alpha = 0.08f),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.26f))
        ) {
            Box(contentAlignment = Alignment.Center) {
                Surface(
                    modifier = Modifier.size(60.dp),
                    shape = CircleShape,
                    color = container,
                    contentColor = foreground
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(if (permissionNeeded) Icons.Default.Info else Icons.Default.AutoAwesome,
                            contentDescription = null, modifier = Modifier.size(30.dp))
                    }
                }
            }
        }
        Text(title, style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold, color = colors.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
                .testTag("silentexec_agent_spacious_readiness")
                .semantics { testTagsAsResourceId = true })
        Text(detail, style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp))
        if (permissionNeeded) {
            TextButton(onClick = onOpenPermissions,
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)) {
                Text(if (ar) "إدارة الصلاحيات" else "Manage permissions")
            }
        }
    }
}
