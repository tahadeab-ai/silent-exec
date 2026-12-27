package com.silentexec.android.ui.screens

import com.silentexec.android.core.PersistedTaskState

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.TraceItem
import com.silentexec.android.ui.displayLabel
import com.silentexec.android.ui.components.ApprovalBanner
import com.silentexec.android.ui.components.ApprovalActions
import com.silentexec.android.ui.components.LtrCodeBlock
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.components.PlanCard
import com.silentexec.android.ui.components.ReasoningAccordion
import com.silentexec.android.ui.components.ToolCallCard
import com.silentexec.android.ui.components.tactilePressScale
import com.silentexec.android.ui.theme.DesignTokens

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AgentScreen(
    state: AgentUiState,
    onOpenModels: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestShizuku: () -> Unit,
    onOpenPermissionsHub: () -> Unit = {},
    onResumeInterruptedTask: (PersistedTaskState) -> Unit = {},
    onDismissResumableTask: (PersistedTaskState) -> Unit = {},
    onCopyDiagnosticReport: () -> Unit = {},
    onDismissCrashBanner: () -> Unit = {},
    onNewSession: () -> Unit,
    onSendGoal: (String) -> Unit,
    onStop: () -> Unit,
    onVoiceClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ar = state.isArabic
    val listState = rememberLazyListState()

    LaunchedEffect(state.traceItems.size) {
        if (state.traceItems.isNotEmpty()) {
            listState.animateScrollToItem(state.traceItems.size - 1)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Compact model toolbar and a distinct capabilities row. Keep the capability
        // labels visible without squeezing the model and three controls into one row.
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = onOpenModels,
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                            LtrTechnicalBanner(
                                text = state.activeProviderLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose a model" },
                                modifier = Modifier.weight(1f),
                                containerColor = Color.Transparent,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    IconButton(onClick = onNewSession, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Default.AddComment, contentDescription = if (ar) "جلسة جديدة" else "New Session",
                            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val screenControlsReady = state.accessibilityEnabled
                    CapabilityControl(
                        active = screenControlsReady,
                        label = if (screenControlsReady) {
                            if (ar) "تحكم الشاشة متاح" else "Screen controls on"
                        } else {
                            if (ar) "تحكم الشاشة متوقف" else "Screen controls off"
                        },
                        onClick = onOpenPermissionsHub,
                        modifier = Modifier.weight(1f)
                    )
                    CapabilityControl(
                        active = state.shizukuAuthorized,
                        label = if (state.shizukuAuthorized) {
                            if (ar) "Shizuku متاح" else "Shizuku on"
                        } else {
                            if (ar) "Shizuku متوقف" else "Shizuku off"
                        },
                        onClick = onRequestShizuku,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        if (state.isRunning) {
            Button(
                onClick = onStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .defaultMinSize(minHeight = 48.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (ar) "إيقاف المهمة" else "Stop task")
            }
        }

        if (state.hasCrashLogBanner && !state.isRunning) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(20.dp))
                        Text(
                            text = if (ar) "تم التقاط تقرير عطل سابق" else "Previous crash report captured",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = onCopyDiagnosticReport,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
                            Text(if (ar) "نسخ" else "Copy")
                        }
                        OutlinedButton(onClick = onDismissCrashBanner,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
                            Text(if (ar) "تجاهل" else "Dismiss")
                        }
                    }
                }
            }
        }

        val resumable = state.resumableTask
        if (resumable != null && !state.isRunning) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (ar) "مهمة متوقفة قابلة للاستئناف" else "Resume interrupted task",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = resumable.goal,
                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = { onResumeInterruptedTask(resumable) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
                            Text(if (ar) "استئناف" else "Resume")
                        }
                        OutlinedButton(onClick = { onDismissResumableTask(resumable) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp)) {
                            Text(if (ar) "تجاهل" else "Dismiss")
                        }
                    }
                }
            }
        }

        // Main Conversation / Execution Stream
        Box(modifier = Modifier.weight(1f)) {
            if (state.traceItems.isEmpty()) {
                EmptyAgentState(
                    isArabic = ar,
                    onQuickAction = onSendGoal,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (state.planSteps.isNotEmpty()) {
                        item(key = "live_plan_card") {
                            PlanCard(steps = state.planSteps, isArabic = ar)
                        }
                    }

                    items(state.traceItems, key = { it.id }) { item ->
                        when (item) {
                            is TraceItem.UserGoal -> UserGoalBubble(item.text)
                            is TraceItem.Observation -> ObservationPill(item, ar)
                            is TraceItem.Reasoning -> {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (item.thought.isNotBlank()) {
                                        ReasoningAccordion(
                                            step = item.step,
                                            thought = item.thought,
                                            isArabic = ar
                                        )
                                    }
                                    ToolCallCard(
                                        step = item.step,
                                        toolName = item.actionWire,
                                        target = item.target,
                                        elapsedMs = item.elapsedMs,
                                        success = null,
                                        details = item.technicalDetails,
                                        isArabic = ar
                                    )
                                }
                            }
                            is TraceItem.ActionResult -> ToolCallCard(
                                step = item.step,
                                toolName = if (item.success) "OK" else "ERR",
                                target = item.message,
                                elapsedMs = item.elapsedMs,
                                success = item.success,
                                details = item.technicalDetails,
                                isArabic = ar
                            )
                            is TraceItem.Confirmation -> {
                                if (item.resolved) {
                                    LtrTechnicalBanner(
                                        text = if (item.approved == true) "Step ${item.step}: Approved" else "Step ${item.step}: Denied",
                                        contentColor = if (item.approved == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            is TraceItem.Summary -> SummaryCard(item, ar)
                            is TraceItem.Error -> ErrorAccordionCard(item.step, item.message, item.technicalDetails, ar)
                        }
                    }

                    if (state.isRunning) {
                        item(key = "thinking_pulse") {
                            ThinkingPulseIndicator(
                                isArabic = ar,
                                elapsedSeconds = state.thinkingElapsedSeconds
                            )
                        }
                    }

                    state.activeTakeOverPrompt?.let { prompt ->
                        item(key = "inline_approval") {
                            ApprovalBanner(prompt = prompt, isArabic = ar)
                        }
                    }
                }
            }
        }

        // Unified Tonal Composer Bar (matches ChatScreen)
        var composerFocused by remember { mutableStateOf(false) }
        val composerBorderColor = if (composerFocused) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
        }
        Surface(
            shape = DesignTokens.ComposerShape,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, composerBorderColor),
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val voiceInteraction = remember { MutableInteractionSource() }
                FilledIconButton(
                    onClick = onVoiceClick,
                    interactionSource = voiceInteraction,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (state.isListening) {
                            MaterialTheme.colorScheme.error.copy(alpha = 0.18f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    ),
                    modifier = Modifier
                        .size(48.dp)
                        .tactilePressScale(voiceInteraction)
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = if (ar) "إدخال صوتي" else "Voice Input",
                        tint = if (state.isListening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                OutlinedTextField(
                    value = state.composerText,
                    onValueChange = { state.composerText = it },
                    placeholder = {
                        Text(
                            text = if (ar) "اطلب مهمة من الوكيل..." else "Ask SilentExec to act...",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (!state.isRunning && state.composerText.isNotBlank()) {
                            onSendGoal(state.composerText)
                        }
                    }),
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { composerFocused = it.isFocused }
                )

                val sendInteraction = remember { MutableInteractionSource() }
                AnimatedContent(targetState = state.isRunning, label = "send_stop_morph") { running ->
                    if (running) {
                        FilledIconButton(
                            onClick = onStop,
                            interactionSource = sendInteraction,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier
                                .size(48.dp)
                                .tactilePressScale(sendInteraction)
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = if (ar) "إيقاف" else "Stop", modifier = Modifier.size(20.dp))
                        }
                    } else {
                        FilledIconButton(
                            onClick = { onSendGoal(state.composerText) },
                            enabled = state.composerText.isNotBlank(),
                            interactionSource = sendInteraction,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .size(48.dp)
                                .tactilePressScale(sendInteraction)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = if (ar) "إرسال" else "Send",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    // Human-in-the-Loop Takeover / Approval Modal Bottom Sheet
    state.activeTakeOverPrompt?.let { prompt ->
        ModalBottomSheet(
            onDismissRequest = prompt.onCancel,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = prompt.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                LtrCodeBlock(text = prompt.reason, borderColor = MaterialTheme.colorScheme.tertiary)
                ApprovalActions(prompt = prompt, isArabic = ar)
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun CapabilityControl(
    active: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(active)
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun StatusDot(active: Boolean) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyAgentState(
    isArabic: Boolean,
    onQuickAction: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val chips = if (isArabic) {
        listOf(
            "افتح اليوتيوب وابحث عن NLP",
            "افتح الواتساب",
            "تحقق من إعدادات Wi-Fi",
            "لخّص الإشعارات"
        )
    } else {
        listOf(
            "Open YouTube & search NLP",
            "Open WhatsApp",
            "Check Wi-Fi settings",
            "Summarize notifications"
        )
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = if (isArabic) "SilentExec — الوكيل الذكي المستقل" else "SilentExec — Autonomous Edge Agent",
            style = MaterialTheme.typography.titleMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (isArabic) "اختر إجراءً سريعاً أو اكتب مهمتك متعددة الخطوات" else "Tap a quick action or type your multi-step task",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            chips.forEach { label ->
                val chipInteraction = remember { MutableInteractionSource() }
                AssistChip(
                    onClick = { onQuickAction(label) },
                    interactionSource = chipInteraction,
                    label = {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content)
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.heightIn(min = 48.dp).tactilePressScale(chipInteraction)
                )
            }
        }
    }
}

@Composable
private fun UserGoalBubble(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.wrapContentWidth()
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun ObservationPill(item: TraceItem.Observation, isArabic: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = Icons.Default.Visibility,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = if (isArabic) "رصد ${item.elementCount} عنصراً" else "Observed ${item.elementCount} nodes",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (item.packageName.isNotBlank()) {
            LtrTechnicalBanner(text = item.packageName, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun SummaryCard(item: TraceItem.Summary, isArabic: Boolean) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Visibility,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = item.source.displayLabel(isArabic),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = item.text,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun ThinkingPulseIndicator(isArabic: Boolean, elapsedSeconds: Int? = null) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
            val label = if (elapsedSeconds != null) {
                if (isArabic) "جارٍ التفكير (${elapsedSeconds}ث)..." else "Thinking (${elapsedSeconds}s)..."
            } else {
                if (isArabic) "جارٍ الرصد والتفكير..." else "Observing & thinking..."
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ErrorAccordionCard(step: Int, message: String, technicalDetails: String?, isArabic: Boolean) {
    ToolCallCard(
        step = step,
        toolName = "ERROR",
        target = message.ifBlank { if (isArabic) "تعذر إكمال الخطوة" else "Step failed" },
        elapsedMs = null,
        success = false,
        details = listOfNotNull(message.takeIf { it.isNotBlank() }, technicalDetails?.takeIf { it.isNotBlank() }).joinToString("\n\n"),
        isArabic = isArabic,
        initiallyExpanded = true
    )
}
