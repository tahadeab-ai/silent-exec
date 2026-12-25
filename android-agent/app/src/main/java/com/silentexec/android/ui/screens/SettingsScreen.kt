package com.silentexec.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.BuildConfig
import com.silentexec.android.R
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.components.LtrCodeBlock
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.components.formatCompactTokens
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: AgentUiState,
    onSetLanguage: (Boolean) -> Unit,
    onSetTheme: (ThemeMode) -> Unit,
    onSetExecutionMode: (ExecutionMode) -> Unit,
    onSetExecutionEngine: (String) -> Unit,
    onSetThinkingMode: (Boolean) -> Unit,
    onSetSafeMode: (Boolean) -> Unit,
    onSetStrictGbnfGrammar: (Boolean) -> Unit = {},
    contextWindowSize: Int = AppSettings.DEFAULT_CONTEXT_WINDOW_SIZE,
    observedLocalContextSize: Int? = null,
    maxOutputTokens: Int = AppSettings.DEFAULT_MAX_OUTPUT_TOKENS,
    kvCacheQuant: String = AppSettings.DEFAULT_KV_CACHE_QUANT,
    onSetContextWindow: (Int) -> Unit = {},
    onSetMaxOutputTokens: (Int) -> Unit = {},
    onSetKvCacheQuant: (String) -> Unit = {},
    onRefreshDiagnostics: () -> Unit = {},
    onCopyDiagnosticReport: () -> Unit = {},
    onClearCrashLog: () -> Unit = {},
    onRequestShizuku: () -> Unit,
    onSaveBridgeConfig: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenPermissionsHub: () -> Unit = {},
    onOpenSkillsManager: () -> Unit = {},
    onRunModelSpeedTest: () -> Unit = {},
    onRunAgentJsonTest: () -> Unit = {},
    onToggleDeveloperDebugOverlay: (Boolean) -> Unit = {},
    onCheckForUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelUpdate: () -> Unit = {},
    onToggleAutoUpdateDiscovery: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ar = state.isArabic
    var selectedTier by remember { mutableStateOf(0) } // 0=Simple, 1=Advanced, 2=Developer
    val tierLabels = if (ar) {
        listOf("بسيط", "متقدم", "المطور")
    } else {
        listOf("Simple", "Advanced", "Developer")
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = if (ar) "الإعدادات" else "Settings",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(8.dp))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                tierLabels.forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = selectedTier == idx,
                        onClick = { selectedTier = idx },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = tierLabels.size),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(label)
                    }
                }
            }
        }

        if (selectedTier != 2) {
            item {
                Card(
                    shape = DesignTokens.CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp).selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.agent_mode_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.agent_mode_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        listOf(ExecutionMode.DRY_RUN, ExecutionMode.INTERACTIVE, ExecutionMode.SILENT).forEach { mode ->
                            val (label, description) = when (mode) {
                                ExecutionMode.DRY_RUN -> R.string.agent_mode_preview to R.string.agent_mode_preview_description
                                ExecutionMode.INTERACTIVE -> R.string.agent_mode_interactive to R.string.agent_mode_interactive_description
                                ExecutionMode.SILENT -> R.string.agent_mode_automatic to R.string.agent_mode_automatic_description
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(
                                        selected = state.executionMode == mode,
                                        enabled = !state.isRunning,
                                        role = Role.RadioButton,
                                        onClick = { onSetExecutionMode(mode) }
                                    )
                                    .padding(vertical = 4.dp)
                            ) {
                                RadioButton(
                                    selected = state.executionMode == mode,
                                    enabled = !state.isRunning,
                                    onClick = null
                                )
                                Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                                    Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        stringResource(description),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    stringResource(R.string.agent_safe_mode_title),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    stringResource(R.string.agent_safe_mode_description),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = state.safeModeEnabled,
                                onCheckedChange = onSetSafeMode
                            )
                        }
                    }
                }
            }
        }

        if (selectedTier == 0) {
            item {
                Card(
                    shape = DesignTokens.CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (ar) "النموذج ووضع التشغيل" else "Active Model & Preset",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = state.activeProviderLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = if (ar) "السياق المطلوب: $contextWindowSize رمز" else "Requested context: $contextWindowSize tokens",
                            style = MaterialTheme.typography.bodySmall
                        )
                        observedLocalContextSize?.let { observed ->
                            Text(
                                text = if (ar) "آخر سياق محلي مقاس: $observed رمز" else "Last observed local context: $observed tokens",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = contextWindowSize == 4096,
                                onClick = { onSetContextWindow(4096) },
                                label = { Text(if (ar) "السرعة (4K)" else "Speed (4K)") }
                            )
                            FilterChip(
                                selected = contextWindowSize == 8192,
                                onClick = { onSetContextWindow(8192) },
                                label = { Text(if (ar) "سياق أوسع (8K)" else "Larger context (8K)") }
                            )
                        }
                    }
                }
            }
        }

        if (selectedTier == 0) {
        item { SettingsPermissionsCard(ar, onOpenPermissionsHub) }

        // 0.5. Skills Manager Card
        item {
            val allSkills = SkillRegistry.listSkills()
            val activeSkills = allSkills.count { it.enabled }
            Card(
                shape = DesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Rounded.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (ar) "مدير المهارات ($activeSkills/${allSkills.size} نشط)"
                            else "Skills Manager ($activeSkills/${allSkills.size} Active)",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = if (ar) "تفعيل/تعطيل المهارات المدمجة أو إنشاء مهارة مخصصة"
                            else "Toggle built-in skills or create custom model tools",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenSkillsManager,
                        shape = DesignTokens.CompactButtonShape,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(if (ar) "إدارة" else "Manage")
                    }
                }
            }
        }
        } // end Simple permissions & skills

        if (selectedTier == 1) {
        // 1. Execution Engine & Thinking Mode Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "محركات التشغيل النشطة" else "Active Runtime Engines",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("llama.cpp ✓", "LiteRT-LM ✓", "Cloud / LAN ✓").forEach { badge ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (ar) "وضع التفكير العميق (<think>)" else "Thinking Mode (<think>)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (ar) "معطّل لخطوات استدعاء الأدوات (JSON) لضمان دقة الأوامر" else "Disabled for JSON tool-calling steps to ensure valid actions",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.thinkingModeEnabled,
                            onCheckedChange = onSetThinkingMode
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (ar) "قواعد GBNF الصارمة (تجريبي)" else "Strict GBNF Grammar (Experimental)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (ar) "معطّل افتراضياً لمنع تعليق نماذج Qwen3/LFM على معالجات ARM" else "Off by default to prevent stalls/aborts on Qwen3/LFM mobile tokenizers",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.strictGbnfGrammar,
                            onCheckedChange = onSetStrictGbnfGrammar
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    val ctxPresets = AppSettings.CONTEXT_PRESETS
                    val ctxIdx = ctxPresets.indices.minByOrNull { index ->
                        kotlin.math.abs(ctxPresets[index].toLong() - contextWindowSize.toLong())
                    } ?: 0
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (ar) "نافذة السياق المطلوبة" else "Requested context window",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = formatCompactTokens(contextWindowSize),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Slider(
                        value = ctxIdx.toFloat(),
                        onValueChange = { raw ->
                            val idx = raw.roundToInt().coerceIn(0, ctxPresets.lastIndex)
                            onSetContextWindow(ctxPresets[idx])
                        },
                        valueRange = 0f..ctxPresets.lastIndex.toFloat(),
                        steps = (ctxPresets.size - 2).coerceAtLeast(0)
                    )

                    Spacer(Modifier.height(6.dp))
                    val outPresets = AppSettings.MAX_OUTPUT_PRESETS
                    val outIdx = outPresets.indexOf(maxOutputTokens).let { if (it >= 0) it else 2 }
                    val outVal = outPresets[outIdx]
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (ar) "الحد الأقصى للإخراج (Max Output)" else "Max Output Tokens",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (outVal == 0) (if (ar) "غير محدود" else "Unlimited") else outVal.toString(),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Slider(
                        value = outIdx.toFloat(),
                        onValueChange = { raw ->
                            val idx = raw.roundToInt().coerceIn(0, outPresets.lastIndex)
                            onSetMaxOutputTokens(outPresets[idx])
                        },
                        valueRange = 0f..outPresets.lastIndex.toFloat(),
                        steps = (outPresets.size - 2).coerceAtLeast(0)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (ar) "تكميم ذاكرة KV (llama.cpp)" else "KV Cache Quantization (llama.cpp)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSettings.KV_QUANT_PRESETS.forEach { quant ->
                            FilterChip(
                                selected = kvCacheQuant.equals(quant, ignoreCase = true),
                                onClick = { onSetKvCacheQuant(quant) },
                                label = { Text(quant) }
                            )
                        }
                    }
                }
            }
        }

        // 3. Accessibility, Overlay & Shizuku Fallback Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.AccessibilityNew, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "أذونات النظام و Shizuku" else "System Permissions & Shizuku",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenAccessibilitySettings, modifier = Modifier.weight(1f)) {
                            Text(
                                if (state.accessibilityEnabled) {
                                    if (ar) "إمكانية الوصول ✓" else "A11y ✓"
                                } else {
                                    if (ar) "تفعيل الوصول" else "Enable A11y"
                                }
                            )
                        }
                        OutlinedButton(onClick = onOpenOverlaySettings, modifier = Modifier.weight(1f)) {
                            Text(
                                if (state.overlayEnabled) {
                                    if (ar) "العرض العلوي ✓" else "Overlay ✓"
                                } else {
                                    if (ar) "إذن العرض" else "Overlay"
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Terminal, contentDescription = null, tint = SilentExecColors.Warning)
                        Text(
                            text = if (state.shizukuAuthorized) {
                                if (ar) "Shizuku مفعّل (بديل بدون روت)" else "Shizuku Authorized"
                            } else {
                                if (ar) "Shizuku غير مصرح" else "Shizuku Not Authorized"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = onRequestShizuku) {
                            Text(if (ar) "تصريح" else "Authorize")
                        }
                    }
                }
            }
        }

        // 4. Desktop LAN Bridge Pairing Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Computer, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "اقتران جسر الحاسوب (LAN Bridge)" else "Desktop LAN Bridge Pairing",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.bridgeHost,
                            onValueChange = { state.bridgeHost = it },
                            label = { Text("Host IP") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = state.bridgePort,
                            onValueChange = { state.bridgePort = it },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.bridgeToken,
                        onValueChange = { state.bridgeToken = it },
                        label = { Text(if (ar) "رمز الاقتران" else "Pairing Token") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = onSaveBridgeConfig, modifier = Modifier.fillMaxWidth()) {
                        Text(if (ar) "حفظ إعدادات الجسر" else "Save Bridge Pairing")
                    }
                }
            }
        }

        } // end Advanced tier
        if (selectedTier == 0) {
        // 5. Language, Theme & Updates Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (ar) "اللغة والمظهر والتحديثات" else "Language, Theme & Updates",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = ar, onClick = { onSetLanguage(true) }, label = { Text("العربية (RTL)") })
                        FilterChip(selected = !ar, onClick = { onSetLanguage(false) }, label = { Text("English (LTR)") })
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = state.themeMode == ThemeMode.DARK, onClick = { onSetTheme(ThemeMode.DARK) }, label = { Text(if (ar) "داكن" else "Dark") })
                        FilterChip(selected = state.themeMode == ThemeMode.LIGHT, onClick = { onSetTheme(ThemeMode.LIGHT) }, label = { Text(if (ar) "فاتح" else "Light") })
                        FilterChip(selected = state.themeMode == ThemeMode.SYSTEM, onClick = { onSetTheme(ThemeMode.SYSTEM) }, label = { Text(if (ar) "النظام" else "System") })
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        LtrTechnicalBanner(text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(onClick = onCheckForUpdate, enabled = !state.isCheckingUpdate && state.updateDownloadProgress == null && !state.updateReady && !state.updateCleanupRequired) {
                            Text(if (ar) "فحص التحديث" else "Check Update")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(if (ar) "فحص تلقائي على Wi-Fi غير محدود (مرة يومياً عند فتح التطبيق)" else "Automatic check on unmetered Wi-Fi (daily when app opens)",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(checked = state.autoUpdateDiscovery, onCheckedChange = onToggleAutoUpdateDiscovery)
                    }
                    state.updateMessage?.let { msg ->
                        Spacer(Modifier.height(8.dp))
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                    state.updateDownloadProgress?.let { pct ->
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    if (state.isCheckingUpdate || state.updateDownloadProgress != null || state.updateReady || state.updateCleanupRequired) {
                        OutlinedButton(onClick = onCancelUpdate) { Text(if (state.updateCleanupRequired) (if (ar) "إعادة محاولة التنظيف" else "Retry cleanup") else (if (ar) "إلغاء التحديث" else "Cancel update")) }
                    }
                    if ((state.availableRelease != null || state.updateReady) && !state.isCheckingUpdate && state.updateDownloadProgress == null) {
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = onInstallUpdate, modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.updateReady) (if (ar) "تثبيت التحديث" else "Install Update")
                            else (if (ar) "تنزيل التحديث" else "Download Update"))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (ar) "تراكب تصحيح الأخطاء" else "Developer Debug Overlay",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = state.developerDebugOverlay,
                            onCheckedChange = onToggleDeveloperDebugOverlay
                        )
                    }
                }
            }
        }

        } // end Simple Language/Theme/Updates
        if (selectedTier == 2) {
        // 4-Metric Performance Dashboard Card
        item {
            Card(
                shape = DesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = if (ar) "لوحة قياس الأداء (4 مقاييس)" else "4-Metric Performance Dashboard",
                        style = MaterialTheme.typography.titleMedium
                    )
                    LtrCodeBlock(
                        text = PerformanceMetrics.formatSummary(
                            contextSize = observedLocalContextSize ?: contextWindowSize,
                            kvQuant = com.silentexec.android.nlp.KvCacheQuant.fromString(kvCacheQuant)
                        )
                    )
                }
            }
        }

        // 6. Diagnostics & Crash Logs Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.BugReport, contentDescription = null, tint = SilentExecColors.Warning)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "التشخيص وسجلات الأعطال" else "Diagnostics & Crash Logs",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = onRefreshDiagnostics,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.width(16.dp))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = if (ar) {
                            "سجل الأحداث الأخيرة وتقارير الأعطال (بدون الحاجة إلى ADB)"
                        } else {
                            "Recent native/agent events and last crash log (zero-ADB)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onRunModelSpeedTest,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Text(if (ar) "اختبار سرعة النموذج" else "Run Model Speed Test")
                        }
                        OutlinedButton(
                            onClick = onRunAgentJsonTest,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Text(if (ar) "اختبار JSON للوكيل" else "Run Agent JSON Test")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onCopyDiagnosticReport,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp),
                            shape = DesignTokens.PrimaryButtonShape
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.width(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (ar) "نسخ تقرير التشخيص" else "Copy Diagnostic Report")
                        }
                        if (state.hasCrashLogBanner) {
                            OutlinedButton(
                                onClick = onClearCrashLog,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.width(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (ar) "مسح" else "Clear")
                            }
                        }
                    }
                    if (state.diagnosticReportPreview.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        LtrCodeBlock(text = state.diagnosticReportPreview.takeLast(2000))
                    }
                }
            }
        }
        } // end Developer tier
    }
}

@Composable
internal fun SettingsPermissionsCard(isArabic: Boolean, onOpen: () -> Unit) {
    val openLabel = if (isArabic) "إدارة الأذونات" else "Manage permissions"
    Card(
        shape = DesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = if (isArabic) "أذونات الميزات" else "Feature permissions",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            Text(
                text = if (isArabic) {
                    "التحكم بالشاشة مطلوب فقط لمهام الوكيل التي تتفاعل مع الشاشة. الدردشة العادية لا تحتاج إليه."
                } else {
                    "Screen control is only needed for agent tasks that interact with the screen. Regular chat does not require it."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = onOpen,
                shape = DesignTokens.PrimaryButtonShape,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(openLabel)
            }
        }
    }
}
