package com.silentexec.android.ui.screens

import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.core.TaskRouteProvenance
import com.silentexec.android.core.UnreadableTaskRecovery
import com.silentexec.android.core.UnreadableTaskKind
import com.silentexec.android.exec.YouTubeSearchHarness

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.R
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.DrawerFilterState
import com.silentexec.android.ui.SmartScrollLatch
import com.silentexec.android.ui.components.ChatParametersSheet
import com.silentexec.android.ui.components.ContextUsageBar
import com.silentexec.android.ui.components.LiveAgentMissionCard
import com.silentexec.android.ui.components.ProChatMessageItem
import com.silentexec.android.ui.theme.DesignTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

private val ChatActionSize = DesignTokens.MinimumTouchTarget
private val ChatActionIconSize = DesignTokens.IconSize

internal fun submitAgentComposerDraft(state: ChatUiState, submit: (String) -> Boolean) {
    if (state.requiresComposerModeReview) return
    val draft = state.composerText
    val goal = draft.trim()
    if (goal.isNotEmpty() && submit(goal) && state.composerText == draft) {
        state.composerText = ""
    }
}

@Composable
private fun HistoryRecoveryActions(ar: Boolean, onRetry: () -> Unit, onPreserve: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = onRetry, modifier = Modifier.fillMaxWidth().heightIn(min = ChatActionSize)) {
            Text(if (ar) "إعادة محاولة تحميل السجل" else "Retry history load")
        }
        TextButton(onClick = onPreserve, modifier = Modifier.fillMaxWidth().heightIn(min = ChatActionSize)) {
            Text(if (ar) "حفظ السجل وبدء جديد" else "Start fresh, preserve history")
        }
    }
}

@Composable
private fun HistorySaveNotice(ar: Boolean, chatState: ChatUiState, onRetry: () -> Unit) {
    if (!chatState.historyLoaded || (!chatState.historySavePending && chatState.historySaveFailure == null)) return
    Text(chatState.historySaveStatusLabel(ar), style = MaterialTheme.typography.bodySmall,
        color = if (chatState.historySaveFailure != null) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant)
    if (chatState.historySaveFailure != null && !chatState.historySavePending) {
        TextButton(onClick = onRetry, enabled = chatState.canRetryHistorySave,
            modifier = Modifier.heightIn(min = ChatActionSize)) {
            Text(if (ar) "إعادة محاولة الحفظ" else "Retry history save")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    agentState: AgentUiState,
    chatState: ChatUiState,
    drawerFilterState: StateFlow<DrawerFilterState>,
    onUpdateDrawerSessions: (List<ChatSession>, String) -> Unit,
    onOpenEngineSwitcher: () -> Unit,
    onSendMessage: (String) -> Unit,
    onStopStreaming: () -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onNewChat: () -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit = {},
    onClearSessions: () -> Unit,
    onRetryHistory: () -> Unit = {},
    onPreserveUnreadableHistory: () -> Unit = {},
    onCopyText: (String) -> Unit,
    onVoiceClick: () -> Unit = {},
    onAttachDocument: (Uri) -> Unit = {},
    onAttachImage: (Uri) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onSetThinkingMode: (Boolean) -> Unit = {},
    onSetContextWindow: (Int) -> Unit = {},
    onSetMaxOutputTokens: (Int) -> Unit = {},
    onSetKvCacheQuant: (String) -> Unit = {},
    onSetTemperature: (Float) -> Unit = {},
    onSetSystemPrompt: (String) -> Unit = {},
    onOpenSkillsManager: () -> Unit = {},
    onSendAgentGoal: (String) -> Boolean = { false },
    onStopAgent: () -> Unit = {},
    onReadAloud: (String) -> Unit = {},
    checkpointCleanupRetryId: String? = null,
    onIsolateUnreadableCheckpoint: (String) -> Unit = {},
    onRetryCheckpointCleanup: (String) -> Unit = {},
    onResumeInterruptedTask: (PersistedTaskState) -> Unit = {},
    onDismissResumableTask: (PersistedTaskState) -> Unit = {},
    modifier: Modifier = Modifier,
    onSendAgentComposerGoal: (String) -> Boolean = onSendAgentGoal,
    onBeforeScopeMutation: () -> Unit = {}
) {
    val ar = agentState.isArabic
    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var showAttachMenu by remember { mutableStateOf(false) }
    var showChatActions by remember { mutableStateOf(false) }
    var drawerSearch by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val drawerSnapshot = chatState.sessions.toList()
    val drawerResult by drawerFilterState.collectAsState()
    SideEffect { onUpdateDrawerSessions(drawerSnapshot, drawerSearch) }
    // MainActivity owns the composer saved state, restoring it before incoming intents.
    var composerFocused by remember { mutableStateOf(false) }

    // ActivityResult can outlive recomposition or be restored after Activity
    // recreation; carry the launch identity, not the chat active when the
    // provider finally returns. A fresh VM deliberately rejects stale picks.
    val attachmentContext = androidx.compose.ui.platform.LocalContext.current
    var documentPickerScope by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var imagePickerScope by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    fun notifyExpiredAttachmentPick() {
        android.widget.Toast.makeText(attachmentContext,
            if (ar) "تغيّرت المحادثة أثناء اختيار الملف. أعد إرفاقه في المحادثة المطلوبة."
            else "The chat changed while choosing the file. Reattach it in the intended conversation.",
            android.widget.Toast.LENGTH_LONG).show()
    }
    val docPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val launchedScope = documentPickerScope
        documentPickerScope = null
        if (uri != null) {
            if (chatState.ownsAttachmentDraftScope(launchedScope)) onAttachDocument(uri)
            else notifyExpiredAttachmentPick()
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val launchedScope = imagePickerScope
        imagePickerScope = null
        if (uri != null) {
            if (chatState.ownsAttachmentDraftScope(launchedScope)) onAttachImage(uri)
            else notifyExpiredAttachmentPick()
        }
    }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val bottomThresholdPx = with(density) { 80.dp.roundToPx() }
    // On short windows the keyboard leaves too little room for the toolbar and
    // composer together. Keep the full touch targets and restore the toolbar
    // as soon as the keyboard is dismissed. The activity-level Stop stays available.
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val compactIme = LocalConfiguration.current.screenHeightDp in 1..400 && imeVisible
    val scrollLatch = remember { SmartScrollLatch() }
    var autoScrollEngaged by remember { mutableStateOf(true) }
    var isProgrammaticScroll by remember { mutableStateOf(false) }

    fun LazyListLayoutInfo.distanceFromBottomPx(): Int {
        if (totalItemsCount == 0) return 0
        val lastVisible = visibleItemsInfo.lastOrNull() ?: return Int.MAX_VALUE
        if (lastVisible.index < totalItemsCount - 1) return Int.MAX_VALUE
        val viewportEnd = viewportEndOffset - afterContentPadding
        return ((lastVisible.offset + lastVisible.size) - viewportEnd).coerceAtLeast(0)
    }

    val isNearBottom by remember {
        derivedStateOf {
            listState.layoutInfo.distanceFromBottomPx() <= bottomThresholdPx
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(
                listState.isScrollInProgress,
                listState.layoutInfo.distanceFromBottomPx(),
                chatState.messages.size
            )
        }.collect { (inProgress, distPx, _) ->
            scrollLatch.onScrollStateChanged(
                isScrollInProgress = inProgress,
                isProgrammaticScroll = isProgrammaticScroll,
                distanceFromBottomPx = distPx,
                thresholdPx = bottomThresholdPx
            )
            autoScrollEngaged = scrollLatch.isAutoScrollEngaged
        }
    }

    val lastMsg = chatState.messages.lastOrNull()
    LaunchedEffect(chatState.messages.size, lastMsg?.content?.length, lastMsg?.reasoningContent?.length) {
        if (chatState.messages.isNotEmpty() && autoScrollEngaged) {
            isProgrammaticScroll = true
            try {
                val lastIdx = chatState.messages.lastIndex
                val layoutInfo = listState.layoutInfo
                val lastItemInfo = layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIdx }
                if (lastItemInfo != null) {
                    val delta = (lastItemInfo.offset + lastItemInfo.size) -
                        (layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding)
                    if (delta > 0) {
                        listState.scrollBy(delta.toFloat())
                    }
                } else {
                    listState.scrollToItem(lastIdx, Int.MAX_VALUE / 2)
                }
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        modifier = modifier.fillMaxSize(),
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier.width(304.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingMd),
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (ar) "سجل المحادثات" else "Chat History",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (chatState.canClearHistory && (chatState.sessions.isNotEmpty() || chatState.historyClearFailed)) {
                            IconButton(
                                onClick = {
                                    scope.launch { drawerState.close() }
                                    onClearSessions()
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteSweep,
                                    contentDescription = if (ar) "مسح الكل" else "Clear all",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(ChatActionIconSize)
                                )
                            }
                        }
                    }

                    Button(
                        onClick = {
                            scope.launch { drawerState.close() }
                            onNewChat()
                        },
                        enabled = chatState.historyLoaded,
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = ChatActionSize)
                    ) {
                        Icon(Icons.Default.AddComment, contentDescription = null, modifier = Modifier.size(ChatActionIconSize))
                        Spacer(Modifier.width(8.dp))
                        Text(if (ar) "+ محادثة جديدة" else "+ New Chat", fontWeight = FontWeight.SemiBold)
                    }

                    OutlinedTextField(
                        value = drawerSearch,
                        onValueChange = {
                            drawerSearch = it
                            // Invalidate old work immediately, before recomposition.
                            onUpdateDrawerSessions(chatState.sessions.toList(), it)
                        },
                        placeholder = {
                            Text(
                                text = if (ar) "ابحث في المحادثات..." else "Search chats...",
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(ChatActionIconSize))
                        },
                        singleLine = true,
                        shape = DesignTokens.CardShape,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

                    val normalizedQuery = drawerSearch.trim().lowercase()
                    val filteredSessions = when {
                        normalizedQuery.isEmpty() -> drawerSnapshot
                        drawerResult.source == drawerSnapshot && drawerResult.query == normalizedQuery ->
                            drawerResult.matches
                        else -> null
                    }

                    if (!chatState.historyLoaded) {
                        Text(chatState.historyStatusLabel(ar), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (chatState.historyRecoveryAvailable) {
                            HistoryRecoveryActions(ar, onRetryHistory, onPreserveUnreadableHistory)
                        }
                    }
                    HistorySaveNotice(ar, chatState, onRetryHistory)
                    if (!chatState.historyLoaded && !chatState.historyClearBlocked) {
                        // Hydration is still pending; no loaded sessions to display.
                    } else if (filteredSessions == null) {
                        Text(
                            text = if (ar) "جارٍ البحث في المحادثات…" else "Searching chats…",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    } else if (filteredSessions.isEmpty()) {
                        Text(
                            text = if (ar) "لا توجد محادثات محفوظة" else "No saved chats",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    } else {
                        val grouped = remember(filteredSessions, ar) {
                            groupSessionsByDate(filteredSessions, ar)
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            grouped.forEach { (groupLabel, groupItems) ->
                                item(key = "hdr_$groupLabel") {
                                    Text(
                                        text = groupLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp, start = 4.dp)
                                    )
                                }
                                items(groupItems, key = { it.id }) { session ->
                                    val isActive = session.id == chatState.activeSessionId
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                                        border = if (isActive) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)) else null,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable(enabled = chatState.historyLoaded) {
                                                scope.launch { drawerState.close() }
                                                onSelectSession(session.id)
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = DesignTokens.SpacingSm, end = DesignTokens.SpacingXs, top = DesignTokens.SpacingXs, bottom = DesignTokens.SpacingXs),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = session.title,
                                                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = if (ar) "${session.messages.size} رسالة" else "${session.messages.size} messages",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            IconButton(
                                                onClick = { onDeleteSession(session.id) },
                                                enabled = chatState.historyLoaded,
                                                modifier = Modifier.size(48.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.DeleteOutline,
                                                    contentDescription = if (ar) "حذف المحادثة: ${session.title}" else "Delete conversation: ${session.title}",
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                                    modifier = Modifier.size(ChatActionIconSize)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // Keep history, model selection, and new chat directly accessible outside compact typing.
            if (!compactIme) Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DesignTokens.SpacingXs, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { scope.launch { drawerState.open() } },
                            modifier = Modifier.size(ChatActionSize)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Menu,
                                contentDescription = if (ar) "سجل المحادثات" else "Chat History",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(ChatActionIconSize)
                            )
                        }

                        Surface(
                            onClick = onOpenEngineSwitcher,
                            shape = DesignTokens.InnerControlShape,
                            color = Color.Transparent,
                            modifier = Modifier.weight(1f).heightIn(min = ChatActionSize)
                        ) {
                            Row(
                                modifier = Modifier.heightIn(min = ChatActionSize).padding(horizontal = DesignTokens.SpacingXs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = agentState.activeProviderLabel.ifBlank {
                                        if (ar) "اختر نموذجًا" else "Choose model"
                                    },
                                    style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Content),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(ChatActionIconSize)
                                )
                            }
                        }

                        Box {
                            IconButton(
                                onClick = { showChatActions = true },
                                modifier = Modifier.size(ChatActionSize)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = if (ar) "المزيد من خيارات المحادثة" else "More chat options",
                                    modifier = Modifier.size(ChatActionIconSize)
                                )
                            }
                            DropdownMenu(
                                expanded = showChatActions,
                                onDismissRequest = { showChatActions = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(if (ar) "المهارات" else "Skills") },
                                    leadingIcon = { Icon(Icons.Rounded.Extension, contentDescription = null) },
                                    onClick = {
                                        showChatActions = false
                                        onOpenSkillsManager()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (ar) "إعدادات السياق" else "Chat Parameters") },
                                    leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                                    onClick = {
                                        showChatActions = false
                                        chatState.showParametersSheet = true
                                    }
                                )
                            }
                        }

                        IconButton(
                            onClick = onNewChat,
                            modifier = Modifier.size(ChatActionSize)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.EditNote,
                                contentDescription = if (ar) "محادثة جديدة" else "New Chat",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(ChatActionIconSize)
                            )
                        }
                    }

                    // Honest Live Context Usage Bar (hidden on empty chats)
                    if (chatState.messages.isNotEmpty()) {
                        ContextUsageBar(
                            usedTokens = chatState.cachedEstimatedUsedTokens,
                            limitTokens = chatState.contextWindowSize,
                            warning = chatState.contextWarning,
                            isArabic = ar,
                            activeEngineContextLimit = chatState.activeEngineContextLimit,
                            modelMaxContext = chatState.activeModelMaxContext,
                            isOffline = agentState.inferenceSource == InferenceSource.OFFLINE
                        )
                    }
                }
            }

        // Resumable Interrupted Task Banner
        val resumable = agentState.resumableTask
        val unreadable = agentState.unreadableCheckpoint
        if (checkpointCleanupRetryId != null && !agentState.isRunning) {
            Surface(
                shape = DesignTokens.CardShape,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(
                        if (ar) "حذف نقطة الاستئناف غير مؤكد" else "Checkpoint cleanup uncertain",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        if (ar) "أعد محاولة الحذف فقط، دون استئناف المهمة. أبق التطبيق مفتوحًا حتى تأكيد الحذف."
                        else "Retry cleanup only, without resuming the task. Keep the app open until cleanup is confirmed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    OutlinedButton(onClick = { onRetryCheckpointCleanup(checkpointCleanupRetryId) },
                        modifier = Modifier.heightIn(min = ChatActionSize)) {
                        Text(if (ar) "إعادة محاولة الحذف" else "Retry cleanup")
                    }
                }
            }
        } else if (unreadable != null && !agentState.isRunning) {
            UnreadableCheckpointControls(unreadable, ar, onIsolateUnreadableCheckpoint)
        } else if (resumable != null && !agentState.isRunning) {
            val recovery = checkpointRecoveryPresentation(resumable, ar)
            Surface(
                shape = DesignTokens.CardShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Column {
                    recovery.notice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = DesignTokens.SpacingMd,
                            vertical = DesignTokens.SpacingXs),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
                    ) {
                        Text(
                            text = recovery.title,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        recovery.goal?.let { shownGoal -> Text(
                            text = shownGoal,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        ) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End
                        ) {
                            InterruptedTaskControls(
                                isArabic = ar,
                                onResume = { onResumeInterruptedTask(resumable) },
                                onDismiss = { onDismissResumableTask(resumable) },
                                reviewOnly = recovery.reviewOnly
                            )
                        }
                    }
                }
            }
        }

        if (chatState.isAgentMode) {
            val mode = agentState.executionMode
            val preview = mode == ExecutionMode.DRY_RUN
            Text(
                text = stringResource(
                    when (mode) {
                        ExecutionMode.DRY_RUN -> R.string.agent_mode_preview_status
                        ExecutionMode.INTERACTIVE -> R.string.agent_mode_interactive_status
                        ExecutionMode.SILENT -> R.string.agent_mode_automatic_status
                    }
                ),
                style = MaterialTheme.typography.labelMedium,
                color = if (preview) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            )
        }
        if (chatState.isAgentMode && !agentState.accessibilityEnabled) {
            Text(
                text = if (ar) "التحكم بالشاشة غير مفعّل" else "Screen control is off",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        if (!chatState.historyLoaded && (!chatState.isAgentMode || chatState.historyInteractionBlocked)) {
            Text(chatState.historyStatusLabel(ar), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp))
            if (chatState.historyRecoveryAvailable) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    HistoryRecoveryActions(ar, onRetryHistory, onPreserveUnreadableHistory)
                }
            }
        }
        if (chatState.historyLoaded && (chatState.historySavePending || chatState.historySaveFailure != null)) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                HistorySaveNotice(ar, chatState, onRetryHistory)
            }
        }
        if (chatState.historyRecoveredFresh) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(if (ar) "حُفظ السجل غير المقروء في مساحة خاصة. يمكنك بدء محادثة جديدة."
                    else "Unreadable history was preserved privately. You can start a new chat.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = chatState::dismissHistoryRecoveredNotice) {
                    Text(if (ar) "تم" else "Dismiss")
                }
            }
        }

        // Message stream or compact empty-state suggestions
        Box(modifier = Modifier.weight(1f)) {
            val isRunningForThisSession = agentState.isRunning &&
                (agentState.runningSessionId == null || agentState.runningSessionId == chatState.activeSessionId)
            val hasAgentCard = isRunningForThisSession || agentState.traceItems.isNotEmpty()
            if (chatState.messages.isEmpty() && !hasAgentCard) {
                EmptyChatStarterGrid(
                    isArabic = ar,
                    modifier = Modifier.align(Alignment.TopCenter),
                    showShortcuts = !imeVisible && !chatState.isAgentMode,
                    isAgentMode = chatState.isAgentMode,
                    onPickStarter = { prompt ->
                        if (!chatState.isStreaming && !agentState.isRunning &&
                            (!chatState.historyInteractionBlocked && (chatState.isAgentMode || chatState.historyLoaded))) {
                            if (chatState.isAgentMode) onSendAgentGoal(prompt) else onSendMessage(prompt)
                        }
                    }
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = DesignTokens.ScreenHorizontalPadding, vertical = DesignTokens.SpacingMd),
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingLg),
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
                            onRegenerate = { onRegenerateMessage(msg.id) },
                            onSpeak = onReadAloud
                        )
                    }
                    if (hasAgentCard) {
                        item(key = "live_agent_mission_card") {
                            LiveAgentMissionCard(agentState = agentState, isRunningForThisSession = isRunningForThisSession)
                        }
                    }
                }
            }

            // Inline "Loading model..." pill shown only during on-demand first load
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
            ) {
                androidx.compose.animation.AnimatedVisibility(visible = chatState.isModelLoading) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                        shadowElevation = 4.dp
                    ) {
                        Text(
                            text = if (ar) "جارٍ تحميل النموذج..." else "Loading model...",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            // Floating "↓" Jump to latest button when user disengaged auto-scroll
            val showJumpToLatest = !autoScrollEngaged && (!isNearBottom || chatState.isStreaming) && chatState.messages.isNotEmpty()
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
            ) {
                androidx.compose.animation.AnimatedVisibility(visible = showJumpToLatest) {
                    FilledIconButton(
                        onClick = {
                            scrollLatch.onJumpToLatest()
                            autoScrollEngaged = true
                            scope.launch {
                                isProgrammaticScroll = true
                                try {
                                    val lastIdx = chatState.messages.lastIndex
                                    if (lastIdx >= 0) listState.animateScrollToItem(lastIdx, Int.MAX_VALUE / 2)
                                } finally {
                                    isProgrammaticScroll = false
                                }
                            }
                        },
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowDownward,
                            contentDescription = if (ar) "الانتقال إلى الأحدث" else "Jump to latest",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // Attachment Preview Chips + Vision Notice
        val attachmentsBlockAgent = chatState.isAgentMode && chatState.pendingAttachments.isNotEmpty()
        if (chatState.pendingAttachments.isNotEmpty()) {
            val hasImage = chatState.pendingAttachments.any { it.kind == AttachmentKind.IMAGE }
            val isLocalTextOnly = agentState.inferenceSource == InferenceSource.OFFLINE &&
                ModelRuntimeType.fromFilename(agentState.activeModelFile) == ModelRuntimeType.LLAMA_CPP
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingXs)
            ) {
                if (attachmentsBlockAgent) {
                    Text(
                        text = if (ar) "انتقل إلى المحادثة لتحليل المرفقات، أو أزلها لتشغيل الوكيل."
                            else "Switch to Chat to analyze attachments, or remove them to run the agent.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    chatState.pendingAttachments.forEach { att ->
                        val supportsVision = !isLocalTextOnly
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            InputChip(
                                selected = true,
                                onClick = {
                                    if (att.needsVisionModelFallback(supportsVision)) {
                                        onOpenEngineSwitcher()
                                    }
                                },
                                leadingIcon = {
                                    if (att.kind == AttachmentKind.IMAGE) {
                                        LocalAttachmentThumbnail(att.imageBytes, att.displayName, ar)
                                    } else {
                                        Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(ChatActionIconSize))
                                    }
                                },
                                label = {
                                    Text(
                                        text = att.formattedSummary(supportsVision),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.widthIn(max = 200.dp).heightIn(min = ChatActionSize)
                            )
                            IconButton(
                                onClick = { onRemoveAttachment(att.id) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = if (ar) "إزالة ${att.displayName}" else "Remove ${att.displayName}",
                                    modifier = Modifier.size(ChatActionIconSize)
                                )
                            }
                        }
                    }
                }
                if (hasImage && isLocalTextOnly) {
                    val hasExtractedImageText = chatState.pendingAttachments.any {
                        it.kind == AttachmentKind.IMAGE && !it.extractedText.isNullOrBlank()
                    }
                    Text(
                        text = when {
                            hasExtractedImageText && ar -> "النموذج الحالي يقرأ النص المستخرج فقط. اضغط لاختيار نموذج يدعم تحليل الصور."
                            hasExtractedImageText -> "The current model can read extracted text only. Tap to choose a vision-capable model."
                            ar -> "لم يُستخرج نص من الصور. التعرّف على النصوص على الجهاز يدعم الحروف اللاتينية، لا العربية. اضغط لاختيار نموذج يدعم تحليل الصور."
                            else -> "No text was extracted from the images. On-device OCR reads Latin script, not Arabic script. Tap to choose a vision-capable model."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clickable { onOpenEngineSwitcher() }
                    )
                }
            }
        }

        fun chooseComposerMode(agent: Boolean) {
            onBeforeScopeMutation()
            chatState.chooseComposerMode(agent)
            agentState.activeTab = if (agent) AgentTab.AGENT else AgentTab.CHAT
        }
        if (chatState.composerLimitExceeded) {
            Text(
                text = when {
                    chatState.composerRestoreRejected && ar -> "تعذر استعادة المسودة المحفوظة لأنها كبيرة جدًا."
                    chatState.composerRestoreRejected -> "The saved draft was too large to restore."
                    ar -> "النص كبير جدًا. لم تتغير مسودتك؛ استخدم نصًا أقصر."
                    else -> "Text is too large. Your draft is unchanged; use a shorter text."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
        if (chatState.requiresComposerModeReview) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                Text(
                    text = if (ar) "اختر وضع المسودة المستعادة قبل الإرسال."
                        else "Choose a mode for the restored draft before sending.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { chooseComposerMode(false) }, modifier = Modifier.weight(1f).heightIn(min = ChatActionSize)
                        .semantics { contentDescription = if (ar) "اختيار المحادثة للمسودة المستعادة" else "Choose Chat for restored draft" }) {
                        Text(if (ar) "المحادثة" else "Chat")
                    }
                    OutlinedButton(onClick = { chooseComposerMode(true) }, modifier = Modifier.weight(1f).heightIn(min = ChatActionSize)
                        .semantics { contentDescription = if (ar) "اختيار الوكيل للمسودة المستعادة" else "Choose Agent for restored draft" }) {
                        Text(if (ar) "الوكيل" else "Agent")
                    }
                }
            }
        }

        // Compact, two-row composer: visual controls are smaller than their touch targets.
        val composerBorderColor = if (composerFocused) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.70f)
        } else {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DesignTokens.SpacingSm, vertical = DesignTokens.SpacingXs)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = DesignTokens.ComposerShape,
                border = BorderStroke(DesignTokens.HairlineBorder, composerBorderColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = DesignTokens.SpacingXs, vertical = 2.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DesignTokens.SpacingSm, vertical = DesignTokens.SpacingXs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = chatState.composerText,
                            onValueChange = {
                                if (it != chatState.composerText) onBeforeScopeMutation()
                                chatState.acceptComposerText(it)
                            },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                textDirection = TextDirection.Content
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    val rawText = chatState.composerText
                                    val text = rawText.trim()
                                    val busy = chatState.isStreaming || agentState.isRunning
                                    if ((text.isNotEmpty() || chatState.pendingAttachments.isNotEmpty()) &&
                                        !busy && !attachmentsBlockAgent && !chatState.requiresComposerModeReview &&
                                        (!chatState.historyInteractionBlocked && (chatState.isAgentMode || chatState.historyLoaded))
                                    ) {
                                        if (chatState.isAgentMode) {
                                            submitAgentComposerDraft(chatState, onSendAgentComposerGoal)
                                        } else {
                                            onBeforeScopeMutation()
                                            chatState.composerText = ""
                                            onSendMessage(if (Regex("""^/skill(?:\s|$)""", RegexOption.IGNORE_CASE)
                                                .containsMatchIn(rawText.trimStart())) rawText
                                            else text.ifEmpty { if (ar) "حلّل المرفق" else "Analyze the attachment" })
                                        }
                                    }
                                }
                            ),
                            decorationBox = { innerTextField ->
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    if (chatState.composerText.isEmpty()) {
                                        Text(
                                            text = when {
                                                chatState.isAgentMode && ar -> "أمر الوكيل للتحكم بالجهاز..."
                                                chatState.isAgentMode -> "Command Agent to control phone..."
                                                ar -> "اكتب رسالتك هنا..."
                                                else -> "Message SilentExec..."
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { composerFocused = it.isFocused }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box {
                                IconButton(
                                    onClick = {
                                        onBeforeScopeMutation()
                                        showAttachMenu = true
                                    },
                                    enabled = !chatState.isStreaming,
                                    modifier = Modifier.size(ChatActionSize).semantics {
                                        contentDescription = if (ar) "إرفاق ملف أو صورة" else "Attach file or image"
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Add,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                val renderedAttachmentScope = chatState.attachmentDraftScopeId
                                DropdownMenu(
                                    expanded = showAttachMenu,
                                    onDismissRequest = { showAttachMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(if (ar) "إرفاق مستند (PDF / نص / كود)" else "Attach Document (PDF / Text / Code)") },
                                        leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                                        onClick = {
                                            onBeforeScopeMutation()
                                            showAttachMenu = false
                                            if (documentPickerScope == null &&
                                                chatState.ownsAttachmentDraftScope(renderedAttachmentScope)) {
                                                documentPickerScope = renderedAttachmentScope
                                                try {
                                                    docPickerLauncher.launch(arrayOf("application/pdf", "text/*"))
                                                } catch (failure: RuntimeException) {
                                                    documentPickerScope = null
                                                    throw failure
                                                }
                                            }
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (ar) "إرفاق صورة" else "Attach Image") },
                                        leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                                        onClick = {
                                            onBeforeScopeMutation()
                                            showAttachMenu = false
                                            if (imagePickerScope == null &&
                                                chatState.ownsAttachmentDraftScope(renderedAttachmentScope)) {
                                                imagePickerScope = renderedAttachmentScope
                                                try {
                                                    imagePickerLauncher.launch(
                                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                                    )
                                                } catch (failure: RuntimeException) {
                                                    imagePickerScope = null
                                                    throw failure
                                                }
                                            }
                                        }
                                    )
                                }
                            }

                            if (!chatState.isAgentMode) {
                                val renderedSession = chatState.activeSessionId
                                val renderedSource = agentState.inferenceSource
                                val renderedModel = agentState.activeModelFile
                                val renderedRequested = agentState.thinkingModeEnabled
                                val state = resolveChatThinkingControlState(renderedSource, renderedModel, renderedRequested)
                                fun canToggleThinking(): Boolean = agentState.activeTab == AgentTab.CHAT &&
                                    chatState.activeSessionId == renderedSession &&
                                    agentState.inferenceSource == renderedSource &&
                                    agentState.activeModelFile == renderedModel &&
                                    agentState.thinkingModeEnabled == renderedRequested &&
                                    !chatState.isAgentMode && !chatState.requiresComposerModeReview &&
                                    chatState.historyLoaded && !chatState.historyInteractionBlocked &&
                                    !agentState.isRunning && !chatState.isStreaming && !chatState.isModelLoading &&
                                    state in setOf(ChatThinkingControlState.REQUEST_OFF, ChatThinkingControlState.REQUEST_ON)
                                ChatComposerThinkingButton(state, canToggleThinking(), ar) {
                                    // Revalidate the exact current Chat/model before applying a setting.
                                    if (canToggleThinking()) onSetThinkingMode(!renderedRequested)
                                }
                            }

                            // Give the mode switch a different accessible label from the Chat tab.
                            val agentActive = chatState.isAgentMode
                            val switchLabel = when {
                                agentActive && ar -> "التبديل إلى وضع المحادثة"
                                agentActive -> "Switch to Chat mode"
                                ar -> "التبديل إلى وضع الوكيل"
                                else -> "Switch to Agent mode"
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .widthIn(min = ChatActionSize)
                                    .heightIn(min = ChatActionSize)
                                    .clip(DesignTokens.InnerControlShape)
                                    .clickable(role = Role.Button) { chooseComposerMode(!agentActive) }
                                    .semantics { contentDescription = switchLabel },
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Surface(
                                    shape = DesignTokens.InnerControlShape,
                                    color = if (agentActive) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = if (agentActive) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = DesignTokens.SpacingSm, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AutoAwesome,
                                            contentDescription = null,
                                            modifier = Modifier.size(if (agentActive) ChatActionIconSize else 18.dp)
                                        )
                                        Text(
                                            text = if (agentActive) {
                                                if (ar) "الوكيل" else "Agent"
                                            } else {
                                                if (ar) "محادثة" else "Chat"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (agentActive) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = if (agentActive) Int.MAX_VALUE else 1,
                                            overflow = if (agentActive) TextOverflow.Clip else TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            IconButton(
                                onClick = onVoiceClick,
                                enabled = !chatState.isStreaming,
                                modifier = Modifier.size(ChatActionSize).semantics {
                                    contentDescription = if (ar) "إدخال صوتي" else "Voice input"
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Mic,
                                    contentDescription = null,
                                    tint = if (agentState.isListening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(if (chatState.isAgentMode) ChatActionIconSize else 18.dp)
                                )
                            }

                            val canSend = !attachmentsBlockAgent && !chatState.requiresComposerModeReview &&
                                (!chatState.historyInteractionBlocked && (chatState.isAgentMode || chatState.historyLoaded)) &&
                                (chatState.composerText.isNotBlank() || chatState.pendingAttachments.isNotEmpty())
                            val isBusy = chatState.isStreaming || agentState.isRunning
                            val actionEnabled = isBusy || canSend
                            val actionBackground = when {
                                isBusy -> MaterialTheme.colorScheme.error
                                canSend -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            }
                            val actionForeground = when {
                                isBusy -> MaterialTheme.colorScheme.onError
                                canSend -> MaterialTheme.colorScheme.onPrimary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            }
                            IconButton(
                                onClick = {
                                    if (isBusy) {
                                        if (agentState.isRunning) onStopAgent() else onStopStreaming()
                                    } else if (canSend) {
                                        val rawText = chatState.composerText
                                        val text = rawText.trim()
                                        if (chatState.isAgentMode) {
                                            submitAgentComposerDraft(chatState, onSendAgentComposerGoal)
                                        } else {
                                            onBeforeScopeMutation()
                                            chatState.composerText = ""
                                            onSendMessage(if (Regex("""^/skill(?:\s|$)""", RegexOption.IGNORE_CASE)
                                                .containsMatchIn(rawText.trimStart())) rawText
                                            else text.ifEmpty { if (ar) "حلّل المرفق" else "Analyze the attachment" })
                                        }
                                    }
                                },
                                enabled = actionEnabled,
                                modifier = Modifier.size(ChatActionSize).semantics {
                                    contentDescription = if (isBusy) {
                                        if (ar) "إيقاف" else "Stop"
                                    } else {
                                        if (ar) "إرسال" else "Send"
                                    }
                                }
                            ) {
                                Box(
                                    modifier = Modifier.size(DesignTokens.ControlVisualSize)
                                        .clip(CircleShape).background(actionBackground),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (isBusy) Icons.Default.Stop else Icons.AutoMirrored.Filled.Send,
                                        contentDescription = null,
                                        tint = actionForeground,
                                        modifier = Modifier.size(if (chatState.isAgentMode) ChatActionIconSize else 18.dp)
                                    )
                                }
                            }
                        }
                    }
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

}

private fun groupSessionsByDate(
    sessions: List<ChatSession>,
    isArabic: Boolean
): List<Pair<String, List<ChatSession>>> {
    val cal = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val todayStart = cal.timeInMillis
    val yesterdayStart = todayStart - 86_400_000L
    val sevenDaysStart = todayStart - 7L * 86_400_000L

    val today = mutableListOf<ChatSession>()
    val yesterday = mutableListOf<ChatSession>()
    val prev7Days = mutableListOf<ChatSession>()
    val older = mutableListOf<ChatSession>()

    for (s in sessions) {
        when {
            s.updatedAtMs >= todayStart -> today.add(s)
            s.updatedAtMs >= yesterdayStart -> yesterday.add(s)
            s.updatedAtMs >= sevenDaysStart -> prev7Days.add(s)
            else -> older.add(s)
        }
    }

    return buildList {
        if (today.isNotEmpty()) add((if (isArabic) "اليوم" else "Today") to today)
        if (yesterday.isNotEmpty()) add((if (isArabic) "أمس" else "Yesterday") to yesterday)
        if (prev7Days.isNotEmpty()) add((if (isArabic) "آخر 7 أيام" else "Previous 7 Days") to prev7Days)
        if (older.isNotEmpty()) add((if (isArabic) "الأقدم" else "Older") to older)
    }
}

// A surviving model-free checkpoint is not proof that its last action
// remained pending: process death can follow an unacknowledged retirement.
internal fun modelFreeResumeNotice(modelFree: Boolean, isArabic: Boolean): String? =
    if (!modelFree) null
    else if (isArabic) "قد تكون الإجراءات السابقة نُفّذت بالفعل. راجع الحالة الفعلية قبل الاستئناف."
    else "Previous actions may already have taken effect. Review the current state before resuming."

internal fun oneShotCheckpointNotice(isArabic: Boolean): String =
    if (isArabic) "قد يكون طلب البحث السابق قد أُرسل. راجع يوتيوب ثم احذف نقطة المهمة فقط؛ الحذف لا يتراجع عن الإجراء ولا يستأنفه."
    else "The previous search may have been dispatched. Check YouTube, then dismiss the checkpoint only; this neither undoes nor resumes the action."

internal fun strictGenericCheckpointReviewNotice(isArabic: Boolean): String =
    if (isArabic) "قد تكون إجراءات الشاشة السابقة نُفّذت. راجع الهاتف يدويًا، ثم احذف نقطة المهمة فقط؛ الحذف لا يعيد التنفيذ ولا يتراجع عن الإجراءات."
    else "Previous screen actions may have taken effect. Review the phone manually, then dismiss the checkpoint only; this neither replays nor undoes any action."

private fun isOrdinaryLegacyReservedStrictGoal(task: PersistedTaskState): Boolean =
    task.routeProvenance == TaskRouteProvenance.LEGACY && !task.modelFree &&
        task.goal.trim() == STRICT_GENERIC_REVIEW_GOAL

/** Same decision for the real recovery card and the MainActivity admission guard.
 * An older model-backed compound search cannot safely use the new fresh-only
 * route. Keep it visible until the user reviews and explicitly dismisses it.
 * Ordinary model-backed single searches and other tasks keep their resume policy.
 */
internal fun checkpointReviewOnlyNotice(task: PersistedTaskState, isArabic: Boolean): String? {
    if (task.isStrictGenericReviewOnly()) return strictGenericCheckpointReviewNotice(isArabic)
    if (isOrdinaryLegacyReservedStrictGoal(task)) return if (isArabic)
        "نص هذه المهمة المحفوظة أصبح محجوزًا للاسترداد الداخلي، لذا لا يمكن استئنافها. راجع الهاتف ثم احذف نقطة المهمة؛ الحذف لا يتراجع عن أي إجراء سابق."
    else "This saved task uses text now reserved for internal recovery, so it cannot be resumed. Check the phone, then dismiss the checkpoint; this does not undo any prior action."
    if (task.isExplicitAppLaunchReviewOnly()) return if (isArabic)
        "قد يكون طلب فتح التطبيق السابق نُفّذ. راجع الهاتف، ثم احذف نقطة المهمة فقط؛ لن يُعاد التنفيذ ولن يُتراجع عنه."
    else "The previous app launch may have taken effect. Check the phone, then dismiss the checkpoint only; this neither replays nor undoes the launch."
    return youTubeCheckpointReviewOnlyNotice(task.goal, task.modelFree, isArabic)
}

/** Pure recovery-card presentation used by the actual Compose controls.
 * Local review-only markers never expose the stored sentinel/goal.
 */
internal data class CheckpointRecoveryPresentation(
    val title: String, val notice: String?, val goal: String?, val reviewOnly: Boolean
) {
    override fun toString(): String = "CheckpointRecoveryPresentation(reviewOnly=$reviewOnly)"
}

internal fun checkpointRecoveryPresentation(task: PersistedTaskState, isArabic: Boolean): CheckpointRecoveryPresentation {
    val reviewNotice = checkpointReviewOnlyNotice(task, isArabic)
    val title = when {
        task.isStrictGenericReviewOnly() -> if (isArabic) "راجع مهمة الشاشة السابقة" else "Review interrupted screen task"
        task.isExplicitAppLaunchReviewOnly() -> if (isArabic) "راجع فتح التطبيق السابق" else "Review interrupted app launch"
        isOrdinaryLegacyReservedStrictGoal(task) -> if (isArabic) "راجع المهمة المحفوظة" else "Review saved task"
        reviewNotice != null -> if (isArabic) "راجع مهمة البحث السابقة" else "Review interrupted search"
        else -> if (isArabic) "استئناف المهمة المتوقفة" else "Resume interrupted task"
    }
    return CheckpointRecoveryPresentation(title, reviewNotice ?: modelFreeResumeNotice(task.modelFree, isArabic),
        task.goal.takeUnless { task.isLocalReviewOnly() }, reviewOnly = reviewNotice != null)
}

internal fun youTubeCheckpointReviewOnlyNotice(goal: String, modelFree: Boolean, isArabic: Boolean): String? {
    if (YouTubeSearchHarness.isNonReplayableCheckpoint(goal, modelFree)) {
        return oneShotCheckpointNotice(isArabic)
    }
    if (YouTubeSearchHarness.parseCompound(goal, enabled = true, resumed = false) == null) return null
    return if (isArabic)
        "لا يمكن استئناف مهمة يوتيوب القديمة بأمان. ربما نُفّذت إجراءات سابقة. راجع يوتيوب وأكمل المتبقي يدوياً؛ حذف نقطة الاستئناف لا يتراجع عن الإجراءات ولا يعيد تنفيذها."
        else "This older YouTube task cannot be resumed safely. Previous actions may have taken effect. Check YouTube and finish manually; dismissing the checkpoint neither undoes nor replays any action."
}

@Composable
internal fun UnreadableCheckpointControls(
    recovery: UnreadableTaskRecovery,
    isArabic: Boolean,
    onConfirmIsolation: (String) -> Unit
) {
    val ar = isArabic
    var confirm by remember(recovery.handleId) { mutableStateOf(false) }
    Surface(
        shape = DesignTokens.CardShape,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                if (recovery.kind == UnreadableTaskKind.UNCERTAIN) {
                    if (ar) "حالة نقطة المهمة غير مؤكدة" else "Checkpoint storage uncertain"
                } else {
                    if (ar) "تعذّرت قراءة نقطة المهمة" else "Saved checkpoint unreadable"
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                when (recovery.kind) {
                    UnreadableTaskKind.ISOLATABLE ->
                        if (ar) "لم تُستبدل النقطة. راجع آثار المهمة السابقة، ثم اختر استردادها أو ابحث يدويًا في يوتيوب."
                        else "It has not been replaced. Review prior effects, then choose recovery or search manually in YouTube."
                    UnreadableTaskKind.PRESERVE_ONLY ->
                        if (ar) "قد تكون نقطة المهمة كبيرة جدًا أو غير مدعومة للعزل الآمن هنا؛ ستبقى محفوظة. ابحث يدويًا في يوتيوب ولا تمسح بيانات التطبيق."
                        else "This saved checkpoint may be too large or unsupported for safe isolation here; it remains preserved. Search manually in YouTube; do not clear app data."
                    UnreadableTaskKind.UNCERTAIN ->
                        if (ar) "لم تُؤكّد حالة التخزين. أعد فتح التطبيق للتحقق؛ لا استئناف تلقائي. يمكنك البحث يدويًا في يوتيوب."
                        else "Storage state is unconfirmed. Restart the app to recheck; no automatic replay. Search manually in YouTube."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (recovery.kind == UnreadableTaskKind.ISOLATABLE && recovery.handleId != null) {
                OutlinedButton(onClick = { confirm = true }, modifier = Modifier.heightIn(min = ChatActionSize)) {
                    Text(if (ar) "مراجعة الاسترداد" else "Review recovery")
                }
            }
        }
    }
    val shownId = recovery.handleId
    if (confirm && recovery.kind == UnreadableTaskKind.ISOLATABLE && shownId != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (ar) "عزل نقطة المهمة المحفوظة؟" else "Isolate the saved checkpoint?") },
            text = {
                Text(if (ar)
                    "سيحتفظ التطبيق بنسخة محلية خاصة من البيانات المتعذّر قراءتها ثم يعزل النقطة من قائمة الاستئناف. لن تُلغى آثار المهمة السابقة ولن تُستأنف تلقائيًا. راجع الهاتف قبل بدء مهمة جديدة."
                    else "A private local copy of the unreadable data will be retained, then the checkpoint isolated from recovery. Prior effects are not undone and the task will not replay. Check the phone before starting a new task.")
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; onConfirmIsolation(shownId) }) {
                    Text(if (ar) "عزل النقطة" else "Isolate checkpoint")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) {
                    Text(if (ar) "إبقاء البيانات" else "Keep data")
                }
            }
        )
    }
}

@Composable
internal fun InterruptedTaskControls(isArabic: Boolean, onResume: () -> Unit, onDismiss: () -> Unit,
    reviewOnly: Boolean = false) {
    if (reviewOnly) {
        OutlinedButton(onClick = onDismiss,
            modifier = Modifier.heightIn(min = ChatActionSize),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
            Text(if (isArabic) "حذف النقطة" else "Dismiss checkpoint", style = MaterialTheme.typography.labelSmall)
        }
        return
    }
    OutlinedButton(
        onClick = onResume,
        modifier = Modifier.heightIn(min = ChatActionSize),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(if (isArabic) "استئناف" else "Resume", style = MaterialTheme.typography.labelSmall)
    }
    IconButton(
        onClick = onDismiss,
        modifier = Modifier.size(ChatActionSize).semantics {
            contentDescription = if (isArabic) "تجاهل المهمة المتوقفة" else "Dismiss interrupted task"
        }
    ) {
        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(ChatActionIconSize))
    }
}

@Composable
internal fun EmptyChatStarterGrid(
    isArabic: Boolean,
    modifier: Modifier = Modifier,
    showShortcuts: Boolean = true,
    isAgentMode: Boolean = false,
    onPickStarter: (String) -> Unit
) {
    Column(
        modifier = modifier
            .widthIn(max = 520.dp)
            .fillMaxHeight()
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = DesignTokens.SpacingLg, vertical = DesignTokens.SpacingSm),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(DesignTokens.NavigationIconSize)
        )
        Spacer(Modifier.height(DesignTokens.SpacingSm))
        Text(
            text = if (isAgentMode) {
                if (isArabic) "وكيل SilentExec" else "SilentExec Agent"
            } else {
                if (isArabic) "محادثة SilentExec" else "SilentExec Chat"
            },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(DesignTokens.SpacingXs))
        Text(
            text = if (isAgentMode) {
                if (isArabic) "صف المهمة التي تريد تنفيذها على جهازك."
                else "Describe a task to perform on your device."
            } else {
                if (isArabic) "اطرح سؤالًا أو أرفق ملفًا للبدء."
                else "Ask a question or attach a file to get started."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (showShortcuts) {
            Spacer(Modifier.height(DesignTokens.SpacingLg))
            // Suggestions remain tappable and use compact list rows. They
            // scroll instead of shrinking or clipping at elevated font scales.
            Column(modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth()) {
                StarterRow(
                    icon = Icons.Default.Description,
                    title = if (isArabic) "تلخيص ملف PDF" else "Summarize a PDF",
                    subtitle = if (isArabic) "تحليل مستند أو تقرير" else "Extract key takeaways",
                    onClick = {
                        onPickStarter(
                            if (isArabic) "لخّص أهم النقاط والأرقام من الملف المرفق بشكل منظم."
                            else "Summarize the key points and action items from my attached document."
                        )
                    }
                )
                StarterDivider()
                StarterRow(
                    icon = Icons.Default.Image,
                    title = if (isArabic) "قراءة نص صورة" else "Read image text",
                    subtitle = if (isArabic) "استخراج النص الظاهر" else "Extract visible text",
                    onClick = {
                        onPickStarter(
                            if (isArabic) "لخّص النص المستخرج من الصورة المرفقة. إذا لم يُستخرج نص، أخبرني."
                            else "Summarize the extracted text from my attached image. If no text was extracted, tell me."
                        )
                    }
                )
                StarterDivider()
                StarterRow(
                    icon = Icons.Default.Code,
                    title = if (isArabic) "كتابة كود Python" else "Write Python code",
                    subtitle = if (isArabic) "كود نظيف مع الشرح" else "Clean snippet & notes",
                    onClick = {
                        onPickStarter(
                            if (isArabic) "اكتب سكربت Python نظيف لمعالجة ملف CSV وحساب الإحصائيات."
                            else "Write a clean Python script to parse a CSV and compute summary stats."
                        )
                    }
                )
                StarterDivider()
                StarterRow(
                    icon = Icons.Default.Psychology,
                    title = if (isArabic) "شرح مفهوم" else "Explain a concept",
                    subtitle = if (isArabic) "شرح مبسط مع أمثلة" else "Clear breakdown",
                    onClick = {
                        onPickStarter(
                            if (isArabic) "اشرح لي آلية عمل الانتباه (Attention) في النماذج اللغوية باختصار مع مثال."
                            else "Explain how KV cache quantization works in LLMs with a concise example."
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun StarterDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 40.dp, end = DesignTokens.SpacingSm),
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
    )
}

@Composable
private fun StarterRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = DesignTokens.MinimumTouchTarget)
            .clip(DesignTokens.InnerControlShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = DesignTokens.SpacingSm, vertical = DesignTokens.SpacingXs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingMd)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(DesignTokens.IconSize))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}


/** Preview only the image bytes already processed by the local attachment picker. */
@Composable
private fun LocalAttachmentThumbnail(bytes: ByteArray?, displayName: String, arabic: Boolean) {
    val thumbnail by produceState<ImageBitmap?>(initialValue = null, key1 = bytes) {
        value = null
        if (bytes == null || bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return@produceState
        value = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || longest > 1280) return@withContext null
            var sample = 1
            while (longest / sample > 96) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }
    }
    val bitmap = thumbnail
    if (bitmap == null) {
        Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(ChatActionIconSize))
    } else {
        Image(
            bitmap = bitmap,
            contentDescription = if (arabic) "معاينة ${displayName}" else "Preview of ${displayName}",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(28.dp).clip(RoundedCornerShape(5.dp))
        )
    }
}
