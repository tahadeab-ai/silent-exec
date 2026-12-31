package com.silentexec.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Tune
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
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
    // Category navigation is UI-only; settings changes use the existing callbacks.
    var selectedPageName by rememberSaveable { mutableStateOf(SettingsPage.INDEX.name) }
    val page = SettingsPage.entries.firstOrNull { it.name == selectedPageName } ?: SettingsPage.INDEX
    val back = { selectedPageName = page.parent.name }
    val navigate: (SettingsPage) -> Unit = { target -> selectedPageName = target.name }
    BackHandler(enabled = page != SettingsPage.INDEX, onBack = back)

    SettingsCanvas(modifier) {
        SettingsPageHeader(page = page, ar = ar, onBack = back)
        // Starting a new category always starts at its first row; the toolbar is
        // pinned and remains reachable even at 200% font scale.
        key(page) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("settings-page-${page.name}"),
                contentPadding = PaddingValues(horizontal = DesignTokens.ScreenHorizontalPadding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingMd)
            ) {
                when (page) {
                    SettingsPage.INDEX -> {
                        item {
                            SettingsIndexList(
                                pages = listOf(
                                    SettingsPage.APPEARANCE,
                                    SettingsPage.CHAT,
                                    SettingsPage.AGENT,
                                    SettingsPage.PRIVACY,
                                    SettingsPage.ADVANCED,
                                    SettingsPage.ABOUT
                                ), ar = ar, onNavigate = navigate
                            )
                        }
                    }

                    SettingsPage.APPEARANCE -> {
                        item {
                            SettingsGroup {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(if (ar) "لغة التطبيق" else "App language", style = MaterialTheme.typography.titleMedium)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        SettingsChoiceChip(selected = ar, onClick = { onSetLanguage(true) }, label = { Text("العربية (RTL)") })
                                        SettingsChoiceChip(selected = !ar, onClick = { onSetLanguage(false) }, label = { Text("English (LTR)") })
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    Text(if (ar) "المظهر" else "Theme", style = MaterialTheme.typography.titleMedium)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.DARK, onClick = { onSetTheme(ThemeMode.DARK) }, label = { Text(if (ar) "داكن" else "Dark") })
                                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.LIGHT, onClick = { onSetTheme(ThemeMode.LIGHT) }, label = { Text(if (ar) "فاتح" else "Light") })
                                        SettingsChoiceChip(selected = state.themeMode == ThemeMode.SYSTEM, onClick = { onSetTheme(ThemeMode.SYSTEM) }, label = { Text(if (ar) "النظام" else "System") })
                                    }
                                }
                            }
                        }
                    }

                    SettingsPage.CHAT -> {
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

                        item {
                            SettingsGroup {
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
                            }
                        }

                        item { SettingsIndexList(listOf(SettingsPage.MODEL_TUNING), ar, navigate) }
                    }

                    SettingsPage.MODEL_TUNING -> {
                        item {
                            SettingsGroup {
                                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    Text(
                                        text = if (ar) "حدود النموذج المحلي" else "Local model limits",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Spacer(Modifier.height(8.dp))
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
                    }

                    SettingsPage.AGENT -> {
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

                    SettingsPage.PRIVACY -> {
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

                        item { SettingsIndexList(listOf(SettingsPage.SYSTEM_PERMISSIONS), ar, navigate) }
                    }

                    SettingsPage.SYSTEM_PERMISSIONS -> {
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
                    }

                    SettingsPage.ADVANCED -> {
                        item { SettingsIndexList(listOf(SettingsPage.DIAGNOSTICS, SettingsPage.EXPERIMENTAL, SettingsPage.DESKTOP_BRIDGE), ar, navigate) }
                    }

                    SettingsPage.DIAGNOSTICS -> {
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
                                        var showReport by rememberSaveable { mutableStateOf(false) }
                                        SettingsOutlinedButton(onClick = { showReport = !showReport }) {
                                            Text(if (showReport) {
                                                if (ar) "إخفاء المعاينة" else "Hide report preview"
                                            } else {
                                                if (ar) "معاينة التقرير" else "Show report preview"
                                            })
                                        }
                                        if (showReport) LtrCodeBlock(text = state.diagnosticReportPreview.takeLast(2000))
                                    }
                                }
                            }
                        }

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
                    }

                    SettingsPage.EXPERIMENTAL -> {
                        item {
                            SettingsGroup {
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
                            }
                        }
                        item {
                            SettingsGroup {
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

                    SettingsPage.DESKTOP_BRIDGE -> {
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
                                            colors = DesignTokens.outlinedFormFieldColors(),
                                            value = state.bridgeHost,
                                            onValueChange = { state.bridgeHost = it },
                                            label = { Text(if (ar) "عنوان المضيف IP" else "Host IP") },
                                            singleLine = true,
                                            shape = DesignTokens.PrimaryButtonShape,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            colors = DesignTokens.outlinedFormFieldColors(),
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
                                        colors = DesignTokens.outlinedFormFieldColors(),
                                        value = state.bridgeToken,
                                        onValueChange = { state.bridgeToken = it },
                                        label = { Text(if (ar) "رمز الاقتران" else "Pairing Token") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
                    }

                    SettingsPage.ABOUT -> {
                        item {
                            SettingsGroup {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(if (ar) "الإصدار والتحديثات" else "Version & updates", style = MaterialTheme.typography.titleMedium)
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
                                    if ((state.availableRelease != null || state.updateReady) && !state.isCheckingUpdate && state.updateDownloadProgress == null && !state.updateCleanupRequired) {
                                        Spacer(Modifier.height(8.dp))
                                        SettingsButton(onClick = onInstallUpdate) {
                                            Text(if (state.updateReady) (if (ar) "تثبيت التحديث" else "Install Update")
                                            else (if (ar) "تنزيل التحديث" else "Download Update"))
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
}

/** Pair the canvas with its semantic foreground even when hosted outside Scaffold. */
@Composable
private fun SettingsCanvas(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground
    ) {
        Column(Modifier.fillMaxSize(), content = content)
    }
}

/** A small route tree keeps less-used settings out of the main page. */
private enum class SettingsPage(
    val english: String,
    val arabic: String,
    val englishSummary: String,
    val arabicSummary: String
) {
    INDEX("Settings", "الإعدادات", "", ""),
    APPEARANCE("Appearance", "المظهر", "Language and theme", "اللغة والمظهر"),
    CHAT("Chat & model", "الدردشة والنموذج", "Model, context and thinking", "النموذج والسياق والتفكير"),
    MODEL_TUNING("Model tuning", "ضبط النموذج", "Context, output and KV cache", "السياق والإخراج وذاكرة KV"),
    AGENT("Agent behavior", "سلوك الوكيل", "Execution mode and safeguards", "وضع التنفيذ وضوابط الأمان"),
    PRIVACY("Permissions & skills", "الأذونات والمهارات", "Device access and tool management", "الوصول للجهاز وإدارة الأدوات"),
    SYSTEM_PERMISSIONS("System permission details", "تفاصيل أذونات النظام", "Accessibility, overlay and Shizuku", "إمكانية الوصول والعرض وShizuku"),
    ADVANCED("Advanced settings", "إعدادات متقدمة", "Diagnostics, experiments and desktop", "التشخيص والتجارب والحاسوب"),
    DIAGNOSTICS("Diagnostics & performance", "التشخيص والأداء", "Troubleshoot and review local metrics", "استكشاف الأخطاء ومراجعة الأداء"),
    EXPERIMENTAL("Experimental runtime", "التشغيل التجريبي", "Grammar and debug overlay", "القواعد وتراكب التصحيح"),
    DESKTOP_BRIDGE("Desktop bridge", "جسر الحاسوب", "LAN pairing", "الاقتران عبر الشبكة المحلية"),
    ABOUT("About & updates", "حول التطبيق والتحديثات", "Version and update controls", "الإصدار والتحكم بالتحديثات");

    fun title(ar: Boolean) = if (ar) arabic else english
    fun summary(ar: Boolean) = if (ar) arabicSummary else englishSummary
    val parent: SettingsPage
        get() = when (this) {
            MODEL_TUNING -> CHAT
            SYSTEM_PERMISSIONS -> PRIVACY
            DIAGNOSTICS, EXPERIMENTAL, DESKTOP_BRIDGE -> ADVANCED
            else -> INDEX
        }
}

private fun SettingsPage.icon(): ImageVector = when (this) {
    SettingsPage.INDEX -> Icons.Default.Settings
    SettingsPage.APPEARANCE -> Icons.Default.Palette
    SettingsPage.CHAT -> Icons.Default.ChatBubbleOutline
    SettingsPage.MODEL_TUNING -> Icons.Default.Memory
    SettingsPage.AGENT -> Icons.Default.SmartToy
    SettingsPage.PRIVACY -> Icons.Default.Security
    SettingsPage.SYSTEM_PERMISSIONS -> Icons.Default.AccessibilityNew
    SettingsPage.ADVANCED -> Icons.Default.Tune
    SettingsPage.DIAGNOSTICS, SettingsPage.EXPERIMENTAL -> Icons.Default.BugReport
    SettingsPage.DESKTOP_BRIDGE -> Icons.Default.Computer
    SettingsPage.ABOUT -> Icons.Default.Info
}

@Composable
private fun SettingsPageHeader(page: SettingsPage, ar: Boolean, onBack: () -> Unit) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = DesignTokens.ScreenHorizontalPadding, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
        ) {
            if (page != SettingsPage.INDEX) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.size(DesignTokens.MinimumTouchTarget).testTag("settings-back")
                        .semantics { contentDescription = if (ar) "رجوع" else "Back" }
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = null,
                        modifier = Modifier.size(DesignTokens.HeaderIconSize)
                    )
                }
            }
            Text(
                page.title(ar),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f)
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** Flat, grouped navigation rows: the index shows categories, not their controls. */
@Composable
private fun SettingsIndexList(
    pages: List<SettingsPage>,
    ar: Boolean,
    onNavigate: (SettingsPage) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        pages.forEachIndexed { index, page ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .testTag("settings-nav-${page.name}")
                    .clickable(role = Role.Button, onClick = { onNavigate(page) })
                    .semantics { contentDescription = page.title(ar) }
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingMd),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    page.icon(), contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(DesignTokens.NavigationIconSize)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(page.title(ar), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        page.summary(ar), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(DesignTokens.HeaderIconSize)
                )
            }
            if (index != pages.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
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
        modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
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
