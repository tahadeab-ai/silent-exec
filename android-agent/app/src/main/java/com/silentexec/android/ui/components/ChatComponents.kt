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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.luminance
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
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
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors
import java.util.Locale

private val CodeBlockBg = Color(0xFF0D1117)
private val CodeBlockHeaderBg = Color(0xFF161B22)
private val CodeBlockText = Color(0xFFE6EDF3)
private val CodeInlineBg = Color(0x287C8BA1)
private val ArabicCharRegex = Regex("[\\u0600-\\u06FF]")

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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContextUsageBar(
    usedTokens: Int,
    limitTokens: Int,
    warning: String?,
    isArabic: Boolean,
    modifier: Modifier = Modifier,
    activeEngineContextLimit: Int = 0,
    modelMaxContext: Int = 0,
    isOffline: Boolean = false
) {
    val estimate = chatContextEstimate(
        usedTokens, limitTokens, activeEngineContextLimit, modelMaxContext, isOffline
    )
    // A large transcript is not a proven context overflow: the formatter may
    // trim older turns and attachment evidence before inference.
    val barColor = MaterialTheme.colorScheme.primary
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
        ) {
            Text(
                text = if (isArabic) "تقدير المحادثة" else "Est. chat",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "~${formatCompactTokens(estimate.transcriptTokens)}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = barColor
            )
            estimate.reportedLocalTokens?.let { tokens ->
                Text(
                    text = if (isArabic) "السعة المحلية المسجلة: ${formatCompactTokens(tokens)}"
                        else "Local cap (reported): ${formatCompactTokens(tokens)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            estimate.requestedTokens?.takeIf { it != estimate.reportedLocalTokens }?.let { tokens ->
                Text(
                    text = if (isArabic) "المطلوب: ${formatCompactTokens(tokens)}"
                        else "Requested: ${formatCompactTokens(tokens)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            estimate.reportedModelMaxTokens?.let { tokens ->
                Text(
                    text = if (isArabic) "حد النموذج المسجل: ${formatCompactTokens(tokens)}"
                        else "Model max (reported): ${formatCompactTokens(tokens)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        estimate.estimateRatio?.let { ratio ->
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
        }
        var dismissedWarning by remember { mutableStateOf<String?>(null) }
        var visibleWarning by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(warning) {
            if (!warning.isNullOrBlank() && warning != dismissedWarning) {
                visibleWarning = warning
                kotlinx.coroutines.delay(5_000L)
                visibleWarning = null
            } else if (warning.isNullOrBlank()) {
                visibleWarning = null
            }
        }
        val shownWarning = visibleWarning
        if (!shownWarning.isNullOrBlank()) {
            Spacer(Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = shownWarning,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        dismissedWarning = warning
                        visibleWarning = null
                    },
                    modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = if (isArabic) "إغلاق" else "Dismiss",
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(DesignTokens.IconSize)
                    )
                }
            }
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
        shape = DesignTokens.CardShape,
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
                    .heightIn(min = DesignTokens.MinimumTouchTarget)
                    .clickable(role = Role.Button) {
                        userToggled = true
                        expanded = !expanded
                    }
                    .padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingXs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(DesignTokens.IconSize)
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
                    modifier = Modifier.size(DesignTokens.IconSize)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProChatMessageItem(
    message: ChatMessage,
    isArabic: Boolean,
    isStreamingGlobal: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onSpeak: (String) -> Unit = {}
) {
    when (message.role) {
        ChatRole.USER -> {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End
            ) {
                if (message.attachmentNames.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs),
                        modifier = Modifier.padding(bottom = DesignTokens.SpacingXs)
                    ) {
                        message.attachmentNames.forEach { name ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                            ) {
                                Row(
                                    modifier = Modifier.widthIn(max = 240.dp).padding(horizontal = DesignTokens.SpacingSm,
                                        vertical = DesignTokens.SpacingXs),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)
                                ) {
                                    Icon(Icons.Default.AttachFile, contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(DesignTokens.IconSize))
                                    Text(
                                        text = name,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.weight(1f, fill = false),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp, bottomStart = 12.dp, bottomEnd = 6.dp),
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
                        modifier = Modifier.padding(horizontal = DesignTokens.SpacingMd, vertical = DesignTokens.SpacingSm)
                    )
                }
            }
        }

        ChatRole.SYSTEM_ERROR -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                // An incomplete model response may retain reasoning only when
                // the request enabled it. Keep it distinct from the error/answer.
                ThinkingAccordion(
                    reasoningContent = message.reasoningContent,
                    isThinking = false,
                    hasAnswerStarted = message.content.isNotBlank(),
                    thinkingDurationSec = message.thinkingDurationSec,
                    isArabic = isArabic
                )
                Surface(
                    shape = DesignTokens.CardShape,
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            textDirection = TextDirection.Content
                        ),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(DesignTokens.SpacingMd)
                    )
                }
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
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Text(
                        text = "SilentExec",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                ThinkingAccordion(
                    reasoningContent = message.reasoningContent,
                    isThinking = message.isThinking,
                    hasAnswerStarted = message.content.isNotBlank(),
                    thinkingDurationSec = message.thinkingDurationSec,
                    isArabic = isArabic
                )

                if (message.usedSkills.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs),
                        modifier = Modifier.padding(bottom = DesignTokens.SpacingXs)
                    ) {
                        message.usedSkills.forEach { skillName ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                            ) {
                                Text(
                                    text = chatSkillBadgeText(skillName, isArabic),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = DesignTokens.SpacingSm, vertical = DesignTokens.SpacingXs)
                                )
                            }
                        }
                    }
                }

                val displayText = when {
                    message.content.isNotEmpty() -> message.content
                    message.isThinking -> ""
                    message.isStreaming -> if (isArabic) "جارٍ التوليد..." else "Generating..."
                    else -> ""
                }

                if (displayText.isNotEmpty()) {
                    if (message.isStreaming) {
                        val splitIdx = remember(displayText.hashCode(), displayText.length) {
                            MarkdownParser.findSafeStreamingSplitIndex(displayText)
                        }
                        if (splitIdx > 0) {
                            val committedParagraphs = remember(message.id, splitIdx, displayText.hashCode()) {
                                displayText.substring(0, splitIdx)
                            }
                            val liveTailParagraph = displayText.substring(splitIdx + 2)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                RichMarkdownContent(
                                    markdown = committedParagraphs,
                                    cacheKey = MarkdownParser.buildMemoKey("${message.id}_committed", committedParagraphs, isComplete = true),
                                    isArabic = isArabic,
                                    onCopyCode = onCopy
                                )
                                if (liveTailParagraph.isNotBlank()) {
                                    RichMarkdownContent(
                                        markdown = liveTailParagraph,
                                        cacheKey = MarkdownParser.buildMemoKey("${message.id}_tail", liveTailParagraph, isComplete = false),
                                        isArabic = isArabic,
                                        onCopyCode = onCopy
                                    )
                                }
                            }
                        } else {
                            RichMarkdownContent(
                                markdown = displayText,
                                cacheKey = MarkdownParser.buildMemoKey(message.id, displayText, isComplete = false),
                                isArabic = isArabic,
                                onCopyCode = onCopy
                            )
                        }
                    } else {
                        RichMarkdownContent(
                            markdown = displayText,
                            cacheKey = MarkdownParser.buildMemoKey(message.id, displayText, isComplete = true),
                            isArabic = isArabic,
                            onCopyCode = onCopy
                        )
                    }
                }

                if (!message.isStreaming && message.content.isNotBlank()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs),
                        modifier = Modifier.padding(top = DesignTokens.SpacingXs)
                    ) {
                        var copiedMessage by remember { mutableStateOf(false) }
                        LaunchedEffect(copiedMessage) {
                            if (copiedMessage) {
                                kotlinx.coroutines.delay(1500L)
                                copiedMessage = false
                            }
                        }
                        IconButton(
                            onClick = {
                                onCopy(message.content)
                                copiedMessage = true
                            },
                            modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                        ) {
                            Icon(
                                imageVector = if (copiedMessage) Icons.Default.Check else Icons.Default.ContentCopy,
                                contentDescription = if (isArabic) "نسخ" else "Copy",
                                tint = if (copiedMessage) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        if (!isStreamingGlobal) {
                            if (!message.localOnlyEvidence &&
                                message.usedSkills.none { it in setOf("math_evaluator", "text_stats", "csv_shape", "unit_convert", "memory_notes") }) {
                                IconButton(
                                    onClick = onRegenerate,
                                    modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = if (isArabic) "إعادة توليد" else "Regenerate",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { onSpeak(message.content) },
                                modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = if (isArabic) "قراءة بصوت عالٍ" else "Read Aloud",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        message.telemetry?.let { t ->
                            val tokSec = String.format(Locale.US, "%.1f", t.tokensPerSec)
                            Text(
                                text = "$tokSec tok/s · ${t.tokenCount} tok",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                modifier = Modifier.padding(horizontal = DesignTokens.SpacingXs, vertical = DesignTokens.SpacingSm)
                            )
                        }
                    }
                }
            }
        }
    }
}

sealed interface MdSegment {
    data class TextBlock(val text: String) : MdSegment
    data class CodeBlock(val language: String, val code: String) : MdSegment
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : MdSegment
    data class BlockquoteBlock(val text: String) : MdSegment
    data object HorizontalRule : MdSegment
}

object MarkdownParser {
    private val FENCE_REGEX = Regex("```([a-zA-Z0-9_+-]*)\\n?([\\s\\S]*?)(?:```|$)")
    private val HR_REGEX = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
    private val TABLE_SEP_REGEX = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")
    private val NUMBERED_LIST_REGEX = Regex("^(\\d+\\.\\s+)(.*)$")

    fun buildMemoKey(messageId: String, content: String, isComplete: Boolean): String {
        return "${messageId}_${content.hashCode()}_${content.length}_$isComplete"
    }

    /**
     * Finds a safe `\n\n` split boundary for streaming Markdown so active code fences
     * and Markdown tables (including header + separator across blanks) stay intact in the live tail.
     */
    fun findSafeStreamingSplitIndex(input: String): Int {
        var latestSafeSplit = -1
        var insideFence = false
        var nextFence = input.indexOf("```")
        // Walk candidate boundaries in order. Each non-overlapping fence token is visited
        // once, with the same prefix semantics as counting complete tokens before each split.
        var split = input.indexOf("\n\n", startIndex = 1)
        while (split >= 0) {
            while (nextFence >= 0 && nextFence <= split - 3) {
                insideFence = !insideFence
                nextFence = input.indexOf("```", startIndex = nextFence + 3)
            }
            if (!insideFence) {
                val lineStart = input.lastIndexOf('\n', startIndex = split - 1) + 1
                val lastLineBefore = input.substring(lineStart, split).trim()
                if (!lastLineBefore.startsWith("|")) {
                    latestSafeSplit = split
                } else {
                    val suffixStart = split + 2
                    val nextLineBreak = input.indexOf('\n', startIndex = suffixStart)
                    val lineEnd = if (nextLineBreak >= 0) nextLineBreak else input.length
                    val firstLineAfter = input.substring(suffixStart, lineEnd).trim()
                    if (!firstLineAfter.startsWith("|") && !TABLE_SEP_REGEX.matches(firstLineAfter)) {
                        latestSafeSplit = split
                    }
                }
            }
            // Consider overlapping blank pairs exactly as the previous reverse search did.
            split = input.indexOf("\n\n", startIndex = split + 1)
        }
        return latestSafeSplit
    }

    fun splitMarkdownBlocks(input: String): List<MdSegment> {
        val segments = mutableListOf<MdSegment>()
        var lastIndex = 0
        for (match in FENCE_REGEX.findAll(input)) {
            if (match.range.first > lastIndex) {
                val textPart = input.substring(lastIndex, match.range.first)
                parseTextSubBlocks(textPart, segments)
            }
            val lang = match.groupValues[1].trim().ifEmpty { "code" }
            val code = match.groupValues[2].trimEnd()
            segments.add(MdSegment.CodeBlock(lang, code))
            lastIndex = match.range.last + 1
        }
        if (lastIndex < input.length) {
            parseTextSubBlocks(input.substring(lastIndex), segments)
        }
        if (segments.isEmpty()) {
            segments.add(MdSegment.TextBlock(input))
        }
        return segments
    }

    private fun parseTextSubBlocks(text: String, out: MutableList<MdSegment>) {
        val lines = text.lines()
        val buf = mutableListOf<String>()

        fun flushBuf() {
            val joined = buf.joinToString("\n").trim()
            if (joined.isNotEmpty()) {
                out.add(MdSegment.TextBlock(joined))
            }
            buf.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (HR_REGEX.matches(line)) {
                flushBuf()
                out.add(MdSegment.HorizontalRule)
                i++
                continue
            }
            if (i + 1 < lines.size &&
                line.trim().startsWith("|") &&
                line.trim().endsWith("|") &&
                TABLE_SEP_REGEX.matches(lines[i + 1])
            ) {
                flushBuf()
                val headers = parseTableRow(line)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val rowLine = lines[i].trim()
                    if (!rowLine.startsWith("|") || !rowLine.contains("|")) break
                    rows.add(parseTableRow(rowLine))
                    i++
                }
                if (headers.isNotEmpty()) {
                    out.add(MdSegment.TableBlock(headers, rows))
                }
                continue
            }
            if (line.trimStart().startsWith(">")) {
                flushBuf()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quoteLines.add(lines[i].trimStart().removePrefix(">").trimStart())
                    i++
                }
                val joinedQuote = quoteLines.joinToString("\n").trim()
                if (joinedQuote.isNotEmpty()) {
                    out.add(MdSegment.BlockquoteBlock(joinedQuote))
                }
                continue
            }
            buf.add(line)
            i++
        }
        flushBuf()
    }

    internal fun matchNumberedList(trimmedLine: String): MatchResult? = NUMBERED_LIST_REGEX.matchEntire(trimmedLine)

    data class ParsedListLine(
        val indentLevel: Int,
        val isChecked: Boolean?,
        val content: String
    )

    private val TASK_CHECKBOX_REGEX = Regex("^[-*]\\s+\\[([ xX])]\\s+(.*)$")
    private val ARABIC_CHAR_REGEX = Regex("[\\u0600-\\u06FF]")
    private val LATIN_RUN_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_./:+\\-*()\\[\\] ]*[A-Za-z0-9)]|[A-Za-z0-9]+")

    fun isolateBidiRuns(text: String): String {
        if (!ARABIC_CHAR_REGEX.containsMatchIn(text)) return text
        if (text.contains('\u2066')) return text
        return LATIN_RUN_REGEX.replace(text) { m ->
            val raw = m.value
            val trimmed = raw.trimEnd()
            val trailingSpaces = raw.substring(trimmed.length)
            "\u2066$trimmed\u2069$trailingSpaces"
        }
    }

    fun parseListLine(rawLine: String): ParsedListLine? {
        val leadingSpaces = rawLine.takeWhile { it == ' ' || it == '\t' }
        val indentLevel = (leadingSpaces.length / 2).coerceIn(0, 1)
        val trimmed = rawLine.trimStart()
        val taskMatch = TASK_CHECKBOX_REGEX.matchEntire(trimmed)
        if (taskMatch != null) {
            val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
            return ParsedListLine(indentLevel, checked, taskMatch.groupValues[2])
        }
        if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
            return ParsedListLine(indentLevel, null, trimmed.drop(2))
        }
        return null
    }

    fun computeTableColumnWidthsDp(headers: List<String>, rows: List<List<String>>): List<Int> {
        return headers.indices.map { colIdx ->
            val maxChars = maxOf(
                headers[colIdx].length,
                rows.maxOfOrNull { it.getOrElse(colIdx) { "" }.length } ?: 0
            )
            (maxChars * 8 + 24).coerceIn(88, 220)
        }
    }

    fun parseTableRow(line: String): List<String> {
        val inner = line.trim().removePrefix("|").removeSuffix("|")
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var inCode = false
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length && inner[i + 1] == '|') {
                cur.append('|')
                i += 2
                continue
            }
            if (ch == '`') {
                inCode = !inCode
                cur.append(ch)
            } else if (ch == '|' && !inCode) {
                cells.add(cur.toString().trim())
                cur.clear()
            } else {
                cur.append(ch)
            }
            i++
        }
        cells.add(cur.toString().trim())
        return cells
    }
}

internal fun formatRichInline(text: String, linkColor: Color, isArabic: Boolean): AnnotatedString {
    val lines = text.lines()
    return buildAnnotatedString {
        lines.forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trimStart()
            when {
                trimmed.startsWith("### ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp)) {
                        appendInlineSpans(trimmed.removePrefix("### "), linkColor, isArabic)
                    }
                }
                trimmed.startsWith("## ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp)) {
                        appendInlineSpans(trimmed.removePrefix("## "), linkColor, isArabic)
                    }
                }
                trimmed.startsWith("# ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 18.sp)) {
                        appendInlineSpans(trimmed.removePrefix("# "), linkColor, isArabic)
                    }
                }
                else -> {
                    val listItem = MarkdownParser.parseListLine(rawLine)
                    if (listItem != null) {
                        val indent = if (listItem.indentLevel > 0) "    " else ""
                        val bullet = when (listItem.isChecked) {
                            true -> "☑ "
                            false -> "☐ "
                            null -> if (listItem.indentLevel > 0) "◦ " else "• "
                        }
                        append(indent)
                        append(bullet)
                        appendInlineSpans(listItem.content, linkColor, isArabic)
                    } else {
                        val numMatch = MarkdownParser.matchNumberedList(trimmed)
                        if (numMatch != null) {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                                append(numMatch.groupValues[1])
                            }
                            appendInlineSpans(numMatch.groupValues[2], linkColor, isArabic)
                        } else {
                            appendInlineSpans(rawLine, linkColor, isArabic)
                        }
                    }
                }
            }
            if (idx < lines.lastIndex) append("\n")
        }
    }
}

private val RICH_INLINE_TOKEN_REGEX = Regex("(\\*\\*[^*]+\\*\\*|~~[^~]+~~|!\\[[^\\]\\r\\n]{0,160}]\\([^\\s()]{1,2048}\\)|(?<!!)\\[[^\\]]+]\\([^)]+\\)|`[^`]+`|(?<!\\*)\\*(?!\\s)[^*\\n]+?(?<!\\s)\\*(?!\\*))")

private fun AnnotatedString.Builder.appendInlineSpans(line: String, linkColor: Color, isArabic: Boolean) {
    var pos = 0
    for (m in RICH_INLINE_TOKEN_REGEX.findAll(line)) {
        if (m.range.first > pos) {
            append(MarkdownParser.isolateBidiRuns(line.substring(pos, m.range.first)))
        }
        val tok = m.value
        when {
            tok.startsWith("**") && tok.endsWith("**") && tok.length >= 4 -> {
                val inner = tok.substring(2, tok.length - 2)
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInlineCodeAndText(inner)
                }
            }
            tok.startsWith("~~") && tok.endsWith("~~") && tok.length >= 4 -> {
                val inner = tok.substring(2, tok.length - 2)
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    appendInlineCodeAndText(inner)
                }
            }
            tok.startsWith("![") -> {
                // Model-supplied image destinations are not fetched or exposed as links.
                val description = tok.substring(2, tok.indexOf("](")).trim()
                val placeholder = if (isArabic) "لم تُحمّل الصورة" else "Image not loaded"
                withStyle(SpanStyle(color = linkColor, fontStyle = FontStyle.Italic)) {
                    append(placeholder)
                    if (description.isNotEmpty()) {
                        append(": ")
                        append(MarkdownParser.isolateBidiRuns(description))
                    }
                }
            }
            tok.startsWith("[") && tok.contains("](") && tok.endsWith(")") -> {
                val splitIdx = tok.indexOf("](")
                val label = tok.substring(1, splitIdx)
                val url = tok.substring(splitIdx + 2, tok.length - 1).trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    pushLink(
                        LinkAnnotation.Url(
                            url = url,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline
                                )
                            )
                        )
                    )
                    append(label)
                    pop()
                } else {
                    append(label)
                }
            }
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
            tok.startsWith("*") && tok.endsWith("*") && tok.length >= 2 -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    appendInlineCodeAndText(tok.substring(1, tok.length - 1))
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

private fun AnnotatedString.Builder.appendInlineCodeAndText(text: String) {
    val codeRegex = Regex("`([^`]+)`")
    var pos = 0
    for (m in codeRegex.findAll(text)) {
        if (m.range.first > pos) {
            append(text.substring(pos, m.range.first))
        }
        withStyle(
            SpanStyle(
                fontFamily = FontFamily.Monospace,
                background = CodeInlineBg,
                fontSize = 13.sp
            )
        ) {
            append(" ${m.groupValues[1]} ")
        }
        pos = m.range.last + 1
    }
    if (pos < text.length) {
        append(text.substring(pos))
    }
}

private val SYNTAX_KEYWORDS = setOf(
    "def", "class", "return", "import", "from", "as", "if", "elif", "else", "for", "while",
    "in", "not", "and", "or", "with", "try", "except", "finally", "raise", "async", "await",
    "fun", "val", "var", "object", "when", "sealed", "data", "private", "public", "override",
    "const", "let", "function", "export", "default", "interface", "type", "true", "false", "null",
    "None", "True", "False", "SELECT", "FROM", "WHERE", "INSERT", "UPDATE", "DELETE", "JOIN",
    "int", "void", "bool", "std", "auto", "struct", "include", "echo", "fi", "then", "do", "done"
)

private fun highlightCodeSyntax(code: String, language: String): AnnotatedString {
    val lang = language.lowercase()
    val commentPattern = when {
        lang in setOf("python", "py", "bash", "sh", "zsh", "yaml", "yml") -> "#[^\\n]*"
        lang in setOf("sql") -> "--[^\\n]*"
        else -> "//[^\\n]*|/\\*[\\s\\S]*?\\*/|#[^\\n]*"
    }
    val tokenRegex = Regex(
        "($commentPattern)|" +
            "(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*')|" +
            "(\\b\\d+(?:\\.\\d+)?\\b)|" +
            "(\\b[A-Za-z_][A-Za-z0-9_]*\\b)"
    )
    return buildAnnotatedString {
        var pos = 0
        for (m in tokenRegex.findAll(code)) {
            if (m.range.first > pos) {
                append(code.substring(pos, m.range.first))
            }
            val commentGrp = m.groups[1]?.value
            val stringGrp = m.groups[2]?.value
            val numberGrp = m.groups[3]?.value
            val identGrp = m.groups[4]?.value
            when {
                commentGrp != null -> withStyle(SpanStyle(color = Color(0xFF8B949E), fontStyle = FontStyle.Italic)) {
                    append(commentGrp)
                }
                stringGrp != null -> withStyle(SpanStyle(color = Color(0xFF9ECE6A))) {
                    append(stringGrp)
                }
                numberGrp != null -> withStyle(SpanStyle(color = Color(0xFFFFCB6B))) {
                    append(numberGrp)
                }
                identGrp != null -> {
                    val nextChar = code.getOrNull(m.range.last + 1)
                    when {
                        identGrp in SYNTAX_KEYWORDS -> withStyle(SpanStyle(color = Color(0xFFC792EA), fontWeight = FontWeight.Medium)) {
                            append(identGrp)
                        }
                        nextChar == '(' -> withStyle(SpanStyle(color = Color(0xFF7DCFFF))) {
                            append(identGrp)
                        }
                        else -> append(identGrp)
                    }
                }
                else -> append(m.value)
            }
            pos = m.range.last + 1
        }
        if (pos < code.length) {
            append(code.substring(pos))
        }
    }
}

@Composable
fun RichMarkdownContent(
    markdown: String,
    cacheKey: Any = markdown,
    isArabic: Boolean = false,
    onCopyCode: (String) -> Unit
) {
    val segments = remember(cacheKey, markdown.hashCode(), markdown.length) {
        MarkdownParser.splitMarkdownBlocks(markdown)
    }
    val linkColor = MaterialTheme.colorScheme.primary
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            segments.forEach { seg ->
                when (seg) {
                    is MdSegment.TextBlock -> {
                        val mathSegments = remember(seg.text) { MathTextFormatter.parseSegments(seg.text) }
                        mathSegments.forEach { mSeg ->
                            when (mSeg) {
                                is MathSegment.Prose -> {
                                    val isRtlParagraph = ArabicCharRegex.containsMatchIn(mSeg.text)
                                    Text(
                                        text = formatRichInline(mSeg.text, linkColor, isArabic),
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            textDirection = if (isRtlParagraph) TextDirection.ContentOrRtl else TextDirection.Ltr,
                                            lineHeight = 22.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                is MathSegment.DisplayFormula -> {
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 4.dp)
                                        ) {
                                            Text(
                                                text = mSeg.formula,
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    textDirection = TextDirection.Ltr,
                                                    fontWeight = FontWeight.Medium
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                modifier = Modifier
                                                    .horizontalScroll(rememberScrollState())
                                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    is MdSegment.HorizontalRule -> {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                    is MdSegment.BlockquoteBlock -> {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = formatRichInline(seg.text, linkColor, isArabic),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontStyle = FontStyle.Italic,
                                    lineHeight = 22.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                    is MdSegment.TableBlock -> {
                        val colWidths = remember(seg.headers, seg.rows) {
                            MarkdownParser.computeTableColumnWidthsDp(seg.headers, seg.rows)
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                Row(
                                    modifier = Modifier
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                                        .padding(vertical = 8.dp, horizontal = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    seg.headers.forEachIndexed { cIdx, header ->
                                        Text(
                                            text = formatRichInline(header, linkColor, isArabic),
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                textDirection = TextDirection.ContentOrRtl
                                            ),
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.width(colWidths.getOrElse(cIdx) { 120 }.dp)
                                        )
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
                                seg.rows.forEachIndexed { rIdx, row ->
                                    Row(
                                        modifier = Modifier
                                            .background(
                                                if (rIdx % 2 == 1) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
                                                else Color.Transparent
                                            )
                                            .padding(vertical = 7.dp, horizontal = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        for (cIdx in seg.headers.indices) {
                                            val cell = row.getOrElse(cIdx) { "" }
                                            Text(
                                                text = formatRichInline(cell, linkColor, isArabic),
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    textDirection = TextDirection.ContentOrRtl
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                modifier = Modifier.width(colWidths.getOrElse(cIdx) { 120 }.dp)
                                            )
                                        }
                                    }
                                    if (rIdx < seg.rows.lastIndex) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
                                    }
                                }
                            }
                        }
                    }
                    is MdSegment.CodeBlock -> {
                        var copiedCode by remember(seg.code) { mutableStateOf(false) }
                        LaunchedEffect(copiedCode) {
                            if (copiedCode) {
                                kotlinx.coroutines.delay(1500L)
                                copiedCode = false
                            }
                        }
                        val isLightSurface = MaterialTheme.colorScheme.surface.luminance() > 0.5f
                        val blockBg = if (isLightSurface) MaterialTheme.colorScheme.surfaceVariant else CodeBlockBg
                        val headerBg = if (isLightSurface) MaterialTheme.colorScheme.surface else CodeBlockHeaderBg
                        val borderColor = if (isLightSurface) MaterialTheme.colorScheme.outline.copy(alpha = 0.55f) else Color(0xFF21262D)
                        val langChipBg = if (isLightSurface) MaterialTheme.colorScheme.primaryContainer else Color(0xFF21262D)
                        val langTextColor = if (isLightSurface) MaterialTheme.colorScheme.onPrimaryContainer else Color(0xFF7DCFFF)
                        val copyIdleColor = if (isLightSurface) MaterialTheme.colorScheme.onSurfaceVariant else Color(0xFFCBD5E1)
                        val highlighted = remember(seg.code, seg.language, isLightSurface) {
                            highlightCodeSyntax(seg.code, seg.language)
                        }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Surface(
                                shape = DesignTokens.CardShape,
                                color = blockBg,
                                border = BorderStroke(1.dp, borderColor),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(headerBg)
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = langChipBg
                                        ) {
                                            Text(
                                                text = seg.language,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = langTextColor,
                                                fontFamily = FontFamily.Monospace,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                        Row(
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(role = Role.Button) {
                                                    onCopyCode(seg.code)
                                                    copiedCode = true
                                                }
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (copiedCode) Icons.Default.Check else Icons.Default.ContentCopy,
                                                contentDescription = null,
                                                tint = if (copiedCode) MaterialTheme.colorScheme.secondary else copyIdleColor,
                                                modifier = Modifier.size(DesignTokens.IconSize)
                                            )
                                            Text(
                                                text = if (isArabic) {
                                                    if (copiedCode) "تم النسخ" else "نسخ الكود"
                                                } else {
                                                    if (copiedCode) "Copied" else "Copy code"
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (copiedCode) MaterialTheme.colorScheme.secondary else copyIdleColor
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                    ) {
                                        Text(
                                            text = highlighted,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                lineHeight = 19.sp
                                            ),
                                            color = if (isLightSurface) MaterialTheme.colorScheme.onSurface else CodeBlockText,
                                            softWrap = false,
                                            modifier = Modifier.padding(12.dp)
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
    ModalBottomSheet(onDismissRequest = onDismiss, shape = DesignTokens.ComposerShape) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DesignTokens.SpacingLg, vertical = DesignTokens.SpacingSm),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingMd)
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
                            label = { Text(formatCompactTokens(preset)) },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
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
                            label = { Text(label) },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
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
                            label = { Text(quant) },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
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
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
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
                colors = DesignTokens.outlinedFormFieldColors(),
                value = chatState.chatSystemPrompt,
                onValueChange = onSetSystemPrompt,
                label = { Text(if (isArabic) "موجه النظام (System Prompt)" else "System Prompt") },
                minLines = 2,
                maxLines = 4,
                shape = DesignTokens.CardShape,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}
