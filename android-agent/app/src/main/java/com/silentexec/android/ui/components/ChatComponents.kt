package com.silentexec.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.theme.SilentExecColors
import java.util.Locale

private val CodeBlockBg = Color(0xFF131722)
private val CodeBlockHeaderBg = Color(0xFF1D2333)
private val CodeBlockText = Color(0xFFE2E8F0)
private val CodeInlineBg = Color(0x227C8BA1)

fun formatCompactTokens(tokens: Int): String {
    return when {
        tokens >= 1000 -> {
            val k = tokens / 1000.0
            if (k >= 10.0 || tokens % 1000 == 0) "${tokens / 1000}K"
            else String.format(Locale.US, "%.1fK", k)
        }
        else -> "$tokens"
    }
}

@Composable
fun ContextUsageBar(
    usedTokens: Int,
    limitTokens: Int,
    warning: String?,
    isArabic: Boolean,
    modifier: Modifier = Modifier
) {
    val safeLimit = limitTokens.coerceAtLeast(1)
    val ratio = (usedTokens.toFloat() / safeLimit.toFloat()).coerceIn(0f, 1f)
    val barColor = when {
        ratio > 0.88f -> SilentExecColors.Error
        ratio > 0.70f -> SilentExecColors.Warning
        else -> MaterialTheme.colorScheme.primary
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isArabic) "السياق" else "Context",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "${formatCompactTokens(usedTokens)} / ${formatCompactTokens(safeLimit)} tokens",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = barColor
            )
        }
        Spacer(Modifier.height(3.dp))
        LinearProgressIndicator(
            progress = { ratio },
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
        )
        if (!warning.isNullOrBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = warning,
                style = MaterialTheme.typography.labelSmall,
                color = SilentExecColors.Warning,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ThinkingAccordion(
    reasoningContent: String,
    isThinking: Boolean,
    hasAnswerStarted: Boolean,
    thinkingDurationSec: Double?,
    isArabic: Boolean
) {
    if (reasoningContent.isBlank() && !isThinking) return

    var userToggled by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(isThinking && !hasAnswerStarted) }

    LaunchedEffect(isThinking, hasAnswerStarted) {
        if (!userToggled) {
            expanded = isThinking && !hasAnswerStarted
        }
    }

    val title = when {
        isThinking -> if (isArabic) "جارٍ التفكير..." else "Thinking..."
        thinkingDurationSec != null -> {
            val secStr = String.format(Locale.US, "%.1fs", thinkingDurationSec)
            if (isArabic) "فكّر لمدة $secStr" else "Thought for $secStr"
        }
        else -> if (isArabic) "سلسلة التفكير" else "Thought process"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        userToggled = true
                        expanded = !expanded
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(visible = expanded && reasoningContent.isNotBlank()) {
                Text(
                    text = reasoningContent,
                    style = MaterialTheme.typography.bodySmall.copy(
                        textDirection = TextDirection.Content
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                )
            }
        }
    }
}

@Composable
fun ProChatMessageItem(
    message: ChatMessage,
    isArabic: Boolean,
    isStreamingGlobal: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit
) {
    when (message.role) {
        ChatRole.USER -> {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End
            ) {
                if (message.attachmentNames.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(bottom = 4.dp)
                    ) {
                        message.attachmentNames.forEach { name ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                            ) {
                                Text(
                                    text = "📎 $name",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                    modifier = Modifier.widthIn(max = 310.dp)
                ) {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            textDirection = TextDirection.Content
                        ),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
        }

        ChatRole.SYSTEM_ERROR -> {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SilentExecColors.Error.copy(alpha = 0.10f),
                border = BorderStroke(1.dp, SilentExecColors.Error.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        textDirection = TextDirection.Content
                    ),
                    color = SilentExecColors.Error,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        ChatRole.ASSISTANT -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    Text(
                        text = "SilentExec",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    message.telemetry?.let { t ->
                        val tokSec = String.format(Locale.US, "%.1f", t.tokensPerSec)
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = "⚡ $tokSec tok/s · ${t.tokenCount} tok",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                ThinkingAccordion(
                    reasoningContent = message.reasoningContent,
                    isThinking = message.isThinking,
                    hasAnswerStarted = message.content.isNotBlank(),
                    thinkingDurationSec = message.thinkingDurationSec,
                    isArabic = isArabic
                )

                val displayText = when {
                    message.content.isNotEmpty() -> message.content
                    message.isThinking -> ""
                    message.isStreaming -> if (isArabic) "جارٍ التوليد..." else "Generating..."
                    else -> ""
                }

                if (displayText.isNotEmpty()) {
                    RichMarkdownContent(
                        markdown = displayText,
                        onCopyCode = onCopy
                    )
                }

                if (!message.isStreaming && message.content.isNotBlank()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        TextButton(
                            onClick = { onCopy(message.content) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isArabic) "نسخ" else "Copy", style = MaterialTheme.typography.labelSmall)
                        }
                        if (!isStreamingGlobal) {
                            TextButton(
                                onClick = onRegenerate,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (isArabic) "إعادة توليد" else "Regenerate", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed interface MdSegment {
    data class TextBlock(val text: String) : MdSegment
    data class CodeBlock(val language: String, val code: String) : MdSegment
}

private fun splitMarkdownBlocks(input: String): List<MdSegment> {
    val segments = mutableListOf<MdSegment>()
    val regex = Regex("```([a-zA-Z0-9_+-]*)\\n?([\\s\\S]*?)(?:```|$)")
    var lastIndex = 0
    for (match in regex.findAll(input)) {
        if (match.range.first > lastIndex) {
            val textPart = input.substring(lastIndex, match.range.first).trim()
            if (textPart.isNotEmpty()) segments.add(MdSegment.TextBlock(textPart))
        }
        val lang = match.groupValues[1].trim().ifEmpty { "code" }
        val code = match.groupValues[2].trimEnd()
        segments.add(MdSegment.CodeBlock(lang, code))
        lastIndex = match.range.last + 1
    }
    if (lastIndex < input.length) {
        val tail = input.substring(lastIndex).trim()
        if (tail.isNotEmpty()) segments.add(MdSegment.TextBlock(tail))
    }
    if (segments.isEmpty()) {
        segments.add(MdSegment.TextBlock(input))
    }
    return segments
}

private fun formatRichInline(text: String): AnnotatedString {
    val lines = text.lines()
    return buildAnnotatedString {
        lines.forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trimStart()
            when {
                trimmed.startsWith("### ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp)) {
                        appendInlineSpans(trimmed.removePrefix("### "))
                    }
                }
                trimmed.startsWith("## ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp)) {
                        appendInlineSpans(trimmed.removePrefix("## "))
                    }
                }
                trimmed.startsWith("# ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 18.sp)) {
                        appendInlineSpans(trimmed.removePrefix("# "))
                    }
                }
                trimmed.startsWith("- ") -> {
                    append("• ")
                    appendInlineSpans(trimmed.removePrefix("- "))
                }
                trimmed.startsWith("* ") -> {
                    append("• ")
                    appendInlineSpans(trimmed.removePrefix("* "))
                }
                else -> appendInlineSpans(rawLine)
            }
            if (idx < lines.lastIndex) append("\n")
        }
    }
}

private fun AnnotatedString.Builder.appendInlineSpans(line: String) {
    val tokenRegex = Regex("(`[^`]+`|\\*\\*[^*]+\\*\\*|\\*[^*]+\\*)")
    var pos = 0
    for (m in tokenRegex.findAll(line)) {
        if (m.range.first > pos) {
            append(line.substring(pos, m.range.first))
        }
        val tok = m.value
        when {
            tok.startsWith("`") && tok.endsWith("`") && tok.length >= 2 -> {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = CodeInlineBg,
                        fontSize = 13.sp
                    )
                ) {
                    append(" ${tok.substring(1, tok.length - 1)} ")
                }
            }
            tok.startsWith("**") && tok.endsWith("**") && tok.length >= 4 -> {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("*") && tok.endsWith("*") && tok.length >= 2 -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            else -> append(tok)
        }
        pos = m.range.last + 1
    }
    if (pos < line.length) {
        append(line.substring(pos))
    }
}

@Composable
fun RichMarkdownContent(
    markdown: String,
    onCopyCode: (String) -> Unit
) {
    val segments = remember(markdown) { splitMarkdownBlocks(markdown) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { seg ->
            when (seg) {
                is MdSegment.TextBlock -> {
                    Text(
                        text = formatRichInline(seg.text),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            textDirection = TextDirection.Content,
                            lineHeight = 22.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                is MdSegment.CodeBlock -> {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = CodeBlockBg,
                            border = BorderStroke(1.dp, Color(0xFF2A3245)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(CodeBlockHeaderBg)
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = seg.language,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF93C5FD),
                                        fontFamily = FontFamily.Monospace
                                    )
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .clickable { onCopyCode(seg.code) }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.ContentCopy,
                                            contentDescription = null,
                                            tint = Color(0xFFCBD5E1),
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "Copy code",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFCBD5E1)
                                        )
                                    }
                                }
                                Text(
                                    text = seg.code,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        lineHeight = 19.sp
                                    ),
                                    color = CodeBlockText,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatParametersSheet(
    chatState: ChatUiState,
    thinkingModeEnabled: Boolean,
    isArabic: Boolean,
    onSetThinkingMode: (Boolean) -> Unit,
    onSetContextWindow: (Int) -> Unit,
    onSetMaxOutputTokens: (Int) -> Unit,
    onSetKvCacheQuant: (String) -> Unit,
    onSetTemperature: (Float) -> Unit,
    onSetSystemPrompt: (String) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = if (isArabic) "إعدادات المحادثة والسياق" else "Chat & Context Parameters",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // Context Window (n_ctx)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (isArabic) "حجم نافذة السياق (n_ctx)" else "Context Window (n_ctx)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppSettings.CONTEXT_PRESETS.forEach { preset ->
                        FilterChip(
                            selected = chatState.contextWindowSize == preset,
                            onClick = { onSetContextWindow(preset) },
                            label = { Text(formatCompactTokens(preset)) }
                        )
                    }
                }
            }

            // Max Output Tokens
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (isArabic) "الحد الأقصى للإخراج (n_predict)" else "Max Output Tokens (n_predict)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppSettings.MAX_OUTPUT_PRESETS.forEach { preset ->
                        val label = if (preset == 0) {
                            if (isArabic) "غير محدود" else "Unlimited"
                        } else {
                            preset.toString()
                        }
                        FilterChip(
                            selected = chatState.maxOutputTokens == preset,
                            onClick = { onSetMaxOutputTokens(preset) },
                            label = { Text(label) }
                        )
                    }
                }
            }

            // KV Cache Quantization
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (isArabic) "تكميم ذاكرة KV (للنماذج المحلية)" else "KV Cache Quantization (Local GGUF)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppSettings.KV_QUANT_PRESETS.forEach { quant ->
                        FilterChip(
                            selected = chatState.kvCacheQuant.equals(quant, ignoreCase = true),
                            onClick = { onSetKvCacheQuant(quant) },
                            label = { Text(quant) }
                        )
                    }
                }
            }

            // Thinking Mode Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isArabic) "وضع التفكير (<think>)" else "Thinking Mode (<think>)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (isArabic) "يُظهر سلسلة التفكير داخل بطاقة قابلة للطي" else "Shows reasoning inside a collapsible card",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = thinkingModeEnabled, onCheckedChange = onSetThinkingMode)
            }

            // Temperature Slider
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (isArabic) "درجة الإبداع (Temperature)" else "Temperature",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = String.format(Locale.US, "%.2f", chatState.chatTemperature),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Slider(
                    value = chatState.chatTemperature,
                    onValueChange = onSetTemperature,
                    valueRange = 0.0f..1.5f
                )
            }

            // System Prompt
            OutlinedTextField(
                value = chatState.chatSystemPrompt,
                onValueChange = onSetSystemPrompt,
                label = { Text(if (isArabic) "موجه النظام (System Prompt)" else "System Prompt") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}
