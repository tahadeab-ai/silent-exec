package com.silentexec.android.ui.screens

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
import androidx.compose.foundation.layout.size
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.RowScope
import androidx.compose.ui.graphics.Shape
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
    onSetFastRouterEnabled: (Boolean) -> Unit,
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
        contentPadding = PaddingValues(DesignTokens.ScreenHorizontalPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                text = if (ar) "الإعدادات" else "Settings",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                tierLabels.forEachIndexed { idx, label ->
                    SettingsChoiceChip(
                        selected = selectedTier == idx,
                        onClick = { selectedTier = idx },
                        label = { Text(label) }
                    )
                }
            }
        }

        if (selectedTier != 2) {
            item {
                SettingsGroup {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).selectableGroup(),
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
                                modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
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
                                Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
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
                            SettingsSwitch(checked = state.safeModeEnabled, onCheckedChange = onSetSafeMode, label = stringResource(R.string.agent_safe_mode_title))
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val fastPathLabel = stringResource(R.string.settings_fast_router)
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    fastPathLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    stringResource(R.string.settings_fast_router_description),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            SettingsSwitch(
                                checked = state.fastRouterEnabled,
                                onCheckedChange = onSetFastRouterEnabled,
                                label = fastPathLabel,
                                enabled = !state.isRunning
                            )
                        }
                    }
                }
            }
        }

        if (selectedTier == 0) {
            item {
                SettingsGroup {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SettingsChoiceChip(
                                selected = contextWindowSize == 4096,
                                onClick = { onSetContextWindow(4096) },
                                label = { Text(if (ar) "السرعة (4K)" else "Speed (4K)") }
                            )
                            SettingsChoiceChip(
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

        // Skills Manager
        item {
            val allSkills = SkillRegistry.listSkills()
            val activeSkills = allSkills.count { it.enabled }
            SettingsGroup {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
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
                    }
                    SettingsOutlinedButton(onClick = onOpenSkillsManager) {
                        Text(if (ar) "إدارة" else "Manage")
                    }
                }
            }
        }
        } // end Simple permissions & skills

        if (selectedTier == 1) {
        // 1. Execution Engine & Thinking Mode
        item {
            SettingsGroup {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "محركات التشغيل النشطة" else "Active Runtime Engines",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("llama.cpp ✓", "LiteRT-LM ✓", "Cloud / LAN ✓").forEach { badge ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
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
                        SettingsSwitch(checked = state.thinkingModeEnabled, onCheckedChange = onSetThinkingMode, label = if (ar) "وضع التفكير العميق" else "Thinking Mode")
                    }
                    Spacer(Modifier.height(8.dp))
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
                        SettingsSwitch(checked = state.strictGbnfGrammar, onCheckedChange = onSetStrictGbnfGrammar, label = if (ar) "قواعد GBNF الصارمة" else "Strict GBNF Grammar")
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
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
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

                    Spacer(Modifier.height(4.dp))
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
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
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
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = if (ar) "تكميم ذاكرة KV (llama.cpp)" else "KV Cache Quantization (llama.cpp)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        AppSettings.KV_QUANT_PRESETS.forEach { quant ->
                            SettingsChoiceChip(
                                selected = kvCacheQuant.equals(quant, ignoreCase = true),
                                onClick = { onSetKvCacheQuant(quant) },
                                label = { Text(quant) }
                            )
                        }
                    }
                }
            }
        }

        // 3. Accessibility, Overlay & Shizuku Fallback
        item {
            SettingsGroup {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.AccessibilityNew, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "أذونات النظام و Shizuku" else "System Permissions & Shizuku",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SettingsOutlinedButton(onClick = onOpenAccessibilitySettings) {
                            Text(
                                if (state.accessibilityEnabled) {
                                    if (ar) "إمكانية الوصول ✓" else "A11y ✓"
                                } else {
                                    if (ar) "تفعيل الوصول" else "Enable A11y"
                                }
                            )
                        }
                        SettingsOutlinedButton(onClick = onOpenOverlaySettings) {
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
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Terminal, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                            Text(
                                text = if (state.shizukuAuthorized) {
                                    if (ar) "Shizuku مفعّل (بديل بدون روت)" else "Shizuku Authorized"
                                } else {
                                    if (ar) "Shizuku غير مصرح" else "Shizuku Not Authorized"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        SettingsOutlinedButton(onClick = onRequestShizuku) {
                            Text(if (ar) "تصريح" else "Authorize")
                        }
                    }
                }
            }
        }

        // 4. Desktop LAN Bridge Pairing
        item {
            SettingsGroup {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Computer, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "اقتران جسر الحاسوب (LAN Bridge)" else "Desktop LAN Bridge Pairing",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = state.bridgeHost,
                            onValueChange = { state.bridgeHost = it },
                            label = { Text(if (ar) "عنوان المضيف IP" else "Host IP") },
                            singleLine = true,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = state.bridgePort,
                            onValueChange = { state.bridgePort = it },
                            label = { Text(if (ar) "المنفذ" else "Port") },
                            singleLine = true,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.bridgeToken,
                        onValueChange = { state.bridgeToken = it },
                        label = { Text(if (ar) "رمز الاقتران" else "Pairing Token") },
                        singleLine = true,
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    SettingsButton(onClick = onSaveBridgeConfig) {
                        Text(if (ar) "حفظ إعدادات الجسر" else "Save Bridge Pairing")
                    }
                }
            }
        }

        } // end Advanced tier
        if (selectedTier == 0) {
        // 5. Language, Theme & Updates
        item {
            SettingsGroup {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        text = if (ar) "اللغة والمظهر والتحديثات" else "Language, Theme & Updates",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SettingsChoiceChip(selected = ar, onClick = { onSetLanguage(true) }, label = { Text("العربية (RTL)") })
                        SettingsChoiceChip(selected = !ar, onClick = { onSetLanguage(false) }, label = { Text("English (LTR)") })
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.DARK, onClick = { onSetTheme(ThemeMode.DARK) }, label = { Text(if (ar) "داكن" else "Dark") })
                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.LIGHT, onClick = { onSetTheme(ThemeMode.LIGHT) }, label = { Text(if (ar) "فاتح" else "Light") })
                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.SYSTEM, onClick = { onSetTheme(ThemeMode.SYSTEM) }, label = { Text(if (ar) "النظام" else "System") })
                    }
                    Spacer(Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                            LtrTechnicalBanner(text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        }
                        SettingsOutlinedButton(onClick = onCheckForUpdate, enabled = !state.isCheckingUpdate && state.updateDownloadProgress == null && !state.updateReady && !state.updateCleanupRequired) {
                            Text(if (ar) "فحص التحديث" else "Check Update")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(if (ar) "فحص تلقائي على Wi-Fi غير محدود (مرة يومياً عند فتح التطبيق)" else "Automatic check on unmetered Wi-Fi (daily when app opens)",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        SettingsSwitch(checked = state.autoUpdateDiscovery, onCheckedChange = onToggleAutoUpdateDiscovery, label = if (ar) "فحص التحديث تلقائياً" else "Automatic update check")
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
                        SettingsOutlinedButton(onClick = onCancelUpdate) { Text(if (state.updateCleanupRequired) (if (ar) "إعادة محاولة التنظيف" else "Retry cleanup") else (if (ar) "إلغاء التحديث" else "Cancel update")) }
                    }
                    if ((state.availableRelease != null || state.updateReady) && !state.isCheckingUpdate && state.updateDownloadProgress == null) {
                        Spacer(Modifier.height(8.dp))
                        SettingsButton(onClick = onInstallUpdate) {
                            Text(if (state.updateReady) (if (ar) "تثبيت التحديث" else "Install Update")
                            else (if (ar) "تنزيل التحديث" else "Download Update"))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (ar) "تراكب تصحيح الأخطاء" else "Developer Debug Overlay",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        SettingsSwitch(checked = state.developerDebugOverlay, onCheckedChange = onToggleDeveloperDebugOverlay, label = if (ar) "تراكب تصحيح الأخطاء" else "Developer Debug Overlay")
                    }
                }
            }
        }

        } // end Simple Language/Theme/Updates
        if (selectedTier == 2) {
        // 4-Metric Performance Dashboard
        item {
            SettingsGroup {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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

        // 6. Diagnostics & Crash Logs
        item {
            SettingsGroup {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "التشخيص وسجلات الأعطال" else "Diagnostics & Crash Logs",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onRefreshDiagnostics,
                            modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = if (ar) "تحديث التشخيص" else "Refresh diagnostics", modifier = Modifier.size(DesignTokens.HeaderIconSize))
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
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SettingsOutlinedButton(
                            onClick = onRunModelSpeedTest,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier
                                .heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (ar) "اختبار سرعة النموذج" else "Run Model Speed Test")
                        }
                        SettingsOutlinedButton(
                            onClick = onRunAgentJsonTest,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (ar) "اختبار JSON للوكيل" else "Run Agent JSON Test")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SettingsButton(
                            onClick = onCopyDiagnosticReport,
                            modifier = Modifier
                                .heightIn(min = DesignTokens.MinimumTouchTarget),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                            Spacer(Modifier.width(4.dp))
                            Text(if (ar) "نسخ تقرير التشخيص" else "Copy Diagnostic Report")
                        }
                        if (state.hasCrashLogBanner) {
                            SettingsOutlinedButton(
                                onClick = onClearCrashLog,
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                                Spacer(Modifier.width(4.dp))
                                Text(if (ar) "مسح" else "Clear")
                            }
                        }
                    }
                    if (state.diagnosticReportPreview.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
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
    SettingsGroup {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(DesignTokens.HeaderIconSize))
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
            SettingsOutlinedButton(
                onClick = onOpen,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            ) {
                Text(openLabel)
            }
        }
    }
}

/** Flat settings sections with one quiet visual separator; touch size remains independent of padding. */
@Composable
private fun SettingsGroup(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        content()
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun SettingsChoiceChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit
) {
    FilterChip(
        selected = selected, onClick = onClick, label = label,
        shape = RoundedCornerShape(10.dp)
    )
}

@Composable
private fun SettingsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = DesignTokens.PrimaryButtonShape,
    content: @Composable RowScope.() -> Unit
) {
    Button(
        onClick = onClick, enabled = enabled, shape = shape,
        modifier = modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        content = content
    )
}

@Composable
private fun SettingsOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(12.dp),
    content: @Composable RowScope.() -> Unit
) {
    OutlinedButton(
        onClick = onClick, enabled = enabled, shape = shape,
        modifier = modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        content = content
    )
}

@Composable
private fun SettingsSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    enabled: Boolean = true
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget).semantics { contentDescription = label }
    )
}
