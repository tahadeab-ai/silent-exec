package com.silentexec.android.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.InputChip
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.components.ChatParametersSheet
import com.silentexec.android.ui.components.ContextUsageBar
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.components.ProChatMessageItem
import com.silentexec.android.ui.theme.SilentExecColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    agentState: AgentUiState,
    chatState: ChatUiState,
    onOpenEngineSwitcher: () -> Unit,
    onSendMessage: (String) -> Unit,
    onStopStreaming: () -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onNewChat: () -> Unit,
    onSelectSession: (String) -> Unit,
    onClearSessions: () -> Unit,
    onCopyText: (String) -> Unit,
    onAttachDocument: (Uri) -> Unit = {},
    onAttachImage: (Uri) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onSetThinkingMode: (Boolean) -> Unit = {},
    onSetContextWindow: (Int) -> Unit = {},
    onSetMaxOutputTokens: (Int) -> Unit = {},
    onSetKvCacheQuant: (String) -> Unit = {},
    onSetTemperature: (Float) -> Unit = {},
    onSetSystemPrompt: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ar = agentState.isArabic
    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    var showAttachMenu by remember { mutableStateOf(false) }

    val docPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onAttachDocument(uri)
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onAttachImage(uri)
    }

    val lastMsg = chatState.messages.lastOrNull()
    LaunchedEffect(chatState.messages.size, lastMsg?.content?.length, lastMsg?.reasoningContent?.length) {
        if (chatState.messages.isNotEmpty()) {
            val lastIdx = chatState.messages.lastIndex
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (chatState.isStreaming || lastVisible >= (lastIdx - 2)) {
                listState.scrollToItem(lastIdx)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Top Bar: Engine/Model Switcher + Parameters + History + New Chat
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shape = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        onClick = onOpenEngineSwitcher,
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.weight(1f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                LtrTechnicalBanner(
                                    text = agentState.activeProviderLabel.ifBlank { "Local / Cloud" },
                                    containerColor = Color.Transparent,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Icon(
                                imageVector = Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = { chatState.showParametersSheet = true },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = if (ar) "إعدادات السياق" else "Chat Parameters",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(
                        onClick = { chatState.showSessionSwitcher = true },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = if (ar) "سجل المحادثات" else "Chat History",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(
                        onClick = onNewChat,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AddComment,
                            contentDescription = if (ar) "محادثة جديدة" else "New Chat",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Live Context Usage Bar
                ContextUsageBar(
                    usedTokens = chatState.estimatedUsedTokens(),
                    limitTokens = chatState.contextWindowSize,
                    warning = chatState.contextWarning,
                    isArabic = ar
                )
            }
        }

        // Message Stream or 4-Card Empty Starter Grid
        Box(modifier = Modifier.weight(1f)) {
            if (chatState.messages.isEmpty()) {
                EmptyChatStarterGrid(
                    isArabic = ar,
                    onPickStarter = { prompt ->
                        if (!chatState.isStreaming) onSendMessage(prompt)
                    }
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(chatState.messages, key = { it.id }) { msg ->
                        ProChatMessageItem(
                            message = msg,
                            isArabic = ar,
                            isStreamingGlobal = chatState.isStreaming,
                            onCopy = { text ->
                                clipboard.setText(AnnotatedString(text))
                                onCopyText(text)
                            },
                            onRegenerate = { onRegenerateMessage(msg.id) }
                        )
                    }
                }
            }
        }

        // Attachment Preview Chips + Vision Notice
        if (chatState.pendingAttachments.isNotEmpty()) {
            val hasImage = chatState.pendingAttachments.any { it.kind == AttachmentKind.IMAGE }
            val isLocalTextOnly = agentState.inferenceSource == InferenceSource.OFFLINE
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    chatState.pendingAttachments.forEach { att ->
                        InputChip(
                            selected = true,
                            onClick = {},
                            leadingIcon = {
                                Icon(
                                    imageVector = if (att.kind == AttachmentKind.IMAGE) Icons.Default.Image else Icons.Default.Description,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = att.formattedSummary(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            trailingIcon = {
                                IconButton(
                                    onClick = { onRemoveAttachment(att.id) },
                                    modifier = Modifier.size(18.dp)
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp))
                                }
                            }
                        )
                    }
                }
                if (hasImage && isLocalTextOnly) {
                    Text(
                        text = if (ar) {
                            "ملاحظة: النموذج المحلي نصي فقط؛ استخدم مزود سحابي (مثل Gemini) لتحليل الصور."
                        } else {
                            "Note: Local GGUF is text-only; switch to a Cloud Vision provider (e.g. Gemini) to analyze images."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = SilentExecColors.Warning,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }

        // Composer Bar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box {
                    IconButton(
                        onClick = { showAttachMenu = true },
                        enabled = !chatState.isStreaming,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = if (ar) "إرفاق ملف أو صورة" else "Attach file or image",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    DropdownMenu(
                        expanded = showAttachMenu,
                        onDismissRequest = { showAttachMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (ar) "إرفاق مستند (PDF / نص / كود)" else "Attach Document (PDF / Text / Code)") },
                            leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                            onClick = {
                                showAttachMenu = false
                                docPickerLauncher.launch(arrayOf("application/pdf", "text/*"))
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(if (ar) "إرفاق صورة" else "Attach Image") },
                            leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                            onClick = {
                                showAttachMenu = false
                                imagePickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        )
                    }
                }

                OutlinedTextField(
                    value = chatState.composerText,
                    onValueChange = { chatState.composerText = it },
                    placeholder = {
                        Text(
                            text = if (ar) "اكتب رسالتك هنا..." else "Message SilentExec...",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        textDirection = TextDirection.Content
                    ),
                    maxLines = 5,
                    shape = RoundedCornerShape(20.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val text = chatState.composerText.trim()
                            if ((text.isNotEmpty() || chatState.pendingAttachments.isNotEmpty()) && !chatState.isStreaming) {
                                chatState.composerText = ""
                                onSendMessage(text.ifEmpty { if (ar) "حلّل المرفق" else "Analyze the attachment" })
                            }
                        }
                    ),
                    modifier = Modifier.weight(1f)
                )

                val canSend = chatState.composerText.isNotBlank() || chatState.pendingAttachments.isNotEmpty()
                if (chatState.isStreaming) {
                    FilledIconButton(
                        onClick = onStopStreaming,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = SilentExecColors.Error
                        ),
                        shape = CircleShape,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = if (ar) "إيقاف" else "Stop",
                            tint = Color.White
                        )
                    }
                } else {
                    FilledIconButton(
                        onClick = {
                            val text = chatState.composerText.trim()
                            if (canSend) {
                                chatState.composerText = ""
                                onSendMessage(text.ifEmpty { if (ar) "حلّل المرفق" else "Analyze the attachment" })
                            }
                        },
                        enabled = canSend,
                        shape = CircleShape,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = if (ar) "إرسال" else "Send"
                        )
                    }
                }
            }
        }
    }

    if (chatState.showParametersSheet) {
        ChatParametersSheet(
            chatState = chatState,
            thinkingModeEnabled = agentState.thinkingModeEnabled,
            isArabic = ar,
            onSetThinkingMode = onSetThinkingMode,
            onSetContextWindow = onSetContextWindow,
            onSetMaxOutputTokens = onSetMaxOutputTokens,
            onSetKvCacheQuant = onSetKvCacheQuant,
            onSetTemperature = onSetTemperature,
            onSetSystemPrompt = onSetSystemPrompt,
            onDismiss = { chatState.showParametersSheet = false }
        )
    }

    if (chatState.showSessionSwitcher) {
        ModalBottomSheet(onDismissRequest = { chatState.showSessionSwitcher = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (ar) "سجل المحادثات" else "Chat Sessions",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                chatState.showSessionSwitcher = false
                                onClearSessions()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (ar) "مسح الكل" else "Clear")
                        }
                        Button(
                            onClick = {
                                chatState.showSessionSwitcher = false
                                onNewChat()
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(if (ar) "+ محادثة" else "+ New Chat")
                        }
                    }
                }

                if (chatState.sessions.isEmpty()) {
                    Text(
                        text = if (ar) "لا توجد محادثات محفوظة بعد" else "No saved chat sessions yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    chatState.sessions.forEach { session ->
                        val isActive = session.id == chatState.activeSessionId
                        Card(
                            onClick = {
                                chatState.showSessionSwitcher = false
                                onSelectSession(session.id)
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                width = if (isActive) 2.dp else 1.dp,
                                color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = session.title,
                                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "${session.messages.size} msgs",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun EmptyChatStarterGrid(
    isArabic: Boolean,
    onPickStarter: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(40.dp)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = if (isArabic) "محادثة SilentExec" else "SilentExec Chat",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (isArabic) {
                "ذاكرة متعددة الأدوار، سياق حتى 256K، ودعم الملفات والرموز البرمجية"
            } else {
                "Multi-turn memory, up to 256K context, PDF/code attachments & live streaming"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StarterCard(
                icon = Icons.Default.Speed,
                title = if (isArabic) "اختبار النموذج" else "Test Model",
                subtitle = if (isArabic) "تحقق سريع من السرعة" else "Quick speed check",
                onClick = { onPickStarter("Reply with OK and 2+2=?") },
                modifier = Modifier.weight(1f)
            )
            StarterCard(
                icon = Icons.Default.Code,
                title = if (isArabic) "اختبار JSON" else "Quick JSON Test",
                subtitle = if (isArabic) "فحص إخراج الوكيل" else "Verify Agent JSON",
                onClick = {
                    onPickStarter(
                        "Respond ONLY with valid JSON matching this schema: " +
                            "{\"thought\":\"Open YouTube\",\"action\":\"open_android_app\",\"target\":\"YouTube\",\"platform\":\"android\",\"confidence\":0.95}"
                    )
                },
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StarterCard(
                icon = Icons.Default.Psychology,
                title = if (isArabic) "شرح مفهوم" else "Explain a Concept",
                subtitle = if (isArabic) "شرح مبسط مع أمثلة" else "Clear breakdown",
                onClick = {
                    onPickStarter(
                        if (isArabic) "اشرح لي آلية عمل الانتباه (Attention) في النماذج اللغوية باختصار مع مثال."
                        else "Explain how KV cache quantization works in LLMs with a concise example."
                    )
                },
                modifier = Modifier.weight(1f)
            )
            StarterCard(
                icon = Icons.Default.Code,
                title = if (isArabic) "كتابة كود" else "Write Code",
                subtitle = if (isArabic) "كود نظيف مع الشرح" else "Clean snippet & notes",
                onClick = {
                    onPickStarter(
                        if (isArabic) "اكتب دالة Kotlin لفرز قائمة مهام حسب الأولوية."
                        else "Write a clean Kotlin coroutine retry helper with exponential backoff."
                    )
                },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun StarterCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
