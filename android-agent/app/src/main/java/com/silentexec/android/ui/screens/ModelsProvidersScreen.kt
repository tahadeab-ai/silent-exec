package com.silentexec.android.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.HfRepoSummary
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.RamTier
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelReleaseItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.providerErrorMessage
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.ProviderCatalog
import com.silentexec.android.nlp.ProviderPreset
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.ModelsSection
import com.silentexec.android.ui.ProviderFeedbackKind
import com.silentexec.android.ui.components.LtrCodeBlock
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.theme.DesignTokens
import java.util.Locale

private enum class ModelRuntimeFilterTab(val labelEn: String, val labelAr: String) {
    ALL("All", "الكل"),
    GGUF("GGUF", "GGUF"),
    LITERT_LM("LiteRT-LM", "LiteRT-LM")
}

// Transfers and failures remain actionable alongside installed files, not duplicated in discovery.
private fun ModelCardState.belongsToInventory(): Boolean =
    isDownloaded || isActive || status != null || errorMessage != null

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun ModelsProvidersScreen(
    state: AgentUiState,
    onSelectPreset: (ProviderPreset) -> Unit,
    onSaveCloudConfig: () -> Unit,
    onTestConnection: () -> Unit,
    onRefreshModels: () -> Unit,
    onDownloadModel: (ModelCardState) -> Unit,
    onPauseModel: (ModelCardState) -> Unit,
    onResumeModel: (ModelCardState) -> Unit,
    onCancelModel: (ModelCardState) -> Unit,
    onActivateModel: (ModelCardState) -> Unit,
    onDeleteModel: (ModelCardState) -> Unit,
    onDownloadCustomModel: (ModelReleaseItem) -> Unit = {},
    onImportLocalModel: (Uri) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ar = state.isArabic
    val selectedPreset = ProviderCatalog.findById(state.selectedPresetId)
    val validCloudPreset = selectedPreset != null && selectedPreset.tier != com.silentexec.android.nlp.ProviderTier.LOCAL_GGUF
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // Test/Activate explicitly submit the provider form. Release editing
    // focus as part of that user action so navigation can return when the
    // keyboard closes; normal draft editing and all callbacks stay unchanged.
    fun finishProviderEditing() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    val localModelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportLocalModel(uri)
    }

    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var discoveryHasMore by remember { mutableStateOf(false) }
    var discoveringModels by remember { mutableStateOf(false) }
    var discoverError by remember { mutableStateOf<String?>(null) }
    var discoveryResultRevision by remember { mutableStateOf<Long?>(null) }
    var showProviderModelPicker by remember { mutableStateOf(false) }
    var showProviderMenu by remember { mutableStateOf(false) }
    var providerModelQuery by remember { mutableStateOf("") }
    val discoveryCurrent = discoveryResultRevision == state.providerDiscoveryRevision

    val section = state.modelsSection
    var showStatusDetails by remember(section, state.providerDraftRevision) { mutableStateOf(false) }
    var showSectionMenu by remember { mutableStateOf(false) }
    var selectedTier by remember { mutableStateOf<RamTier?>(null) }
    var showRamMenu by remember { mutableStateOf(false) }
    var selectedRuntimeTab by remember { mutableStateOf(ModelRuntimeFilterTab.ALL) }
    var hfQuery by remember { mutableStateOf("") }
    var hfSearching by remember { mutableStateOf(false) }
    var hfError by remember { mutableStateOf<String?>(null) }
    var hfRepos by remember { mutableStateOf<List<HfRepoSummary>>(emptyList()) }
    var selectedRepoId by remember { mutableStateOf<String?>(null) }
    var repoFiles by remember { mutableStateOf<List<ModelReleaseItem>>(emptyList()) }
    var loadingFiles by remember { mutableStateOf(false) }

    val filteredModels = remember(state.models.toList(), selectedTier, selectedRuntimeTab, section) {
        state.models.filter { m ->
            val sectionMatch = when (section) {
                ModelsSection.INSTALLED -> m.belongsToInventory()
                ModelsSection.DISCOVER -> !m.belongsToInventory()
                ModelsSection.PROVIDERS -> false
            }
            val runtime = ModelRuntimeType.fromFilename(m.release.filename)
            val runtimeMatch = when (selectedRuntimeTab) {
                ModelRuntimeFilterTab.ALL -> true
                ModelRuntimeFilterTab.GGUF -> runtime == ModelRuntimeType.LLAMA_CPP
                ModelRuntimeFilterTab.LITERT_LM -> runtime == ModelRuntimeType.LITERT_LM
            }
            val tierMatch = selectedTier == null ||
                ModelCatalog.findByFilename(m.release.filename)?.ramTier == selectedTier
            sectionMatch && runtimeMatch && tierMatch
        }
    }
    val changeSection: (ModelsSection) -> Unit = { next ->
        if (next != section) {
            state.modelsSection = next
            selectedTier = null
            selectedRuntimeTab = ModelRuntimeFilterTab.ALL
            showRamMenu = false
            showProviderMenu = false
            showProviderModelPicker = false
        }
        showSectionMenu = false
    }

    // Existing header space carries the current-draft result; the form and
    // submit footer do not gain a row. The detailed message is opened only
    // by a deliberate status-button action, never by Test completion.
    val feedbackKind = when {
        state.isTestingCurrentProviderDraft -> ProviderFeedbackKind.TESTING
        state.isTestingConnection -> null // older draft still in flight
        else -> state.providerFeedbackKind
    }
    val statusLabel = when {
        state.isTestingConnection && !state.isTestingCurrentProviderDraft ->
            if (ar) "اختبار سابق" else "Busy"
        else -> when (feedbackKind) {
            ProviderFeedbackKind.TESTING -> if (ar) "جارٍ الاختبار" else "Testing…"
            ProviderFeedbackKind.TEST_FAILED -> if (ar) "فشل الاختبار" else "Test failed"
            ProviderFeedbackKind.INVALID_CONFIG -> if (ar) "غير صالح" else "Invalid"
            ProviderFeedbackKind.TEST_PASSED -> if (ar) "نجح الاختبار" else "Test passed"
            ProviderFeedbackKind.CANCELLED -> if (ar) "غير مكتمل" else "Incomplete"
            ProviderFeedbackKind.ACTIVATED -> if (ar) "تم التفعيل" else "Activated"
            ProviderFeedbackKind.ACTIVATION_FAILED -> if (ar) "فشل التفعيل" else "Save failed"
            ProviderFeedbackKind.NOTICE -> if (ar) "التفاصيل" else "Details"
            ProviderFeedbackKind.NEEDS_TEST -> if (ar) "يلزم الاختبار" else "Needs test"
            null -> if (ar) "لم يُختبر" else "Not tested"
        }
    }
    val statusMessage = if (state.isTestingConnection && !state.isTestingCurrentProviderDraft) {
        if (ar) "اختبار الإعدادات السابقة ما زال جارياً. لم تُختبر هذه الإعدادات."
        else "The previous settings are still being tested. These settings have not been tested."
    } else {
        state.connectionTestMessage ?: if (state.isTestingCurrentProviderDraft) {
            if (ar) "جارٍ اختبار الإعدادات الحالية." else "Testing the current settings."
        } else {
            if (ar) "اختبر إعدادات المزود الحالية قبل التفعيل." else "Test the current provider settings before activation."
        }
    }
    val statusColor = when (feedbackKind) {
        ProviderFeedbackKind.TEST_FAILED, ProviderFeedbackKind.INVALID_CONFIG,
        ProviderFeedbackKind.ACTIVATION_FAILED -> MaterialTheme.colorScheme.error
        ProviderFeedbackKind.TEST_PASSED, ProviderFeedbackKind.ACTIVATED -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val configuration = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    val inlineMemoryFilter = configuration.screenWidthDp >= 520 &&
        configuration.screenHeightDp in 1..400 && fontScale <= 1.3f
    val stackSearchActions = configuration.screenWidthDp < 400 || fontScale > 1.3f
    val memoryFilter: @Composable () -> Unit = {
        Box {
            val tierLabel = selectedTier?.let { if (ar) it.labelAr else it.labelEn }
                ?: if (ar) "الكل" else "All"
            TextButton(
                onClick = { showRamMenu = true },
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            ) {
                Text(if (ar) "الذاكرة: $tierLabel" else "Memory: $tierLabel")
                Spacer(Modifier.width(8.dp))
                Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            DropdownMenu(expanded = showRamMenu, onDismissRequest = { showRamMenu = false }) {
                DropdownMenuItem(
                    text = { Text(if (ar) "كل فئات الذاكرة" else "All memory tiers") },
                    onClick = { selectedTier = null; showRamMenu = false }
                )
                RamTier.entries.forEach { tier ->
                    DropdownMenuItem(
                        text = { Text(if (ar) tier.labelAr else tier.labelEn) },
                        onClick = { selectedTier = tier; showRamMenu = false }
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
    ) {
        // Keep the destination reachable even while scrolling through long catalogs.
        Column(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.ScreenHorizontalPadding)) {
            Text(
                text = if (ar) "النماذج" else "Models",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            if (section == ModelsSection.PROVIDERS || configuration.screenWidthDp < 360 ||
                configuration.screenHeightDp in 1..400 || fontScale > 1.3f) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.weight(1f)) {
                        OutlinedButton(
                            onClick = { showSectionMenu = true },
                            contentPadding = if (section == ModelsSection.PROVIDERS)
                                PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                            else androidx.compose.material3.ButtonDefaults.ContentPadding,
                            modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                                .testTag("models_section_picker")
                        ) {
                            Text(
                                if (ar) section.labelAr else section.labelEn,
                                Modifier.weight(1f),
                                style = if (section == ModelsSection.PROVIDERS) MaterialTheme.typography.labelMedium
                                    else MaterialTheme.typography.labelLarge,
                                maxLines = if (section == ModelsSection.PROVIDERS) 1 else Int.MAX_VALUE,
                                overflow = if (section == ModelsSection.PROVIDERS) TextOverflow.Ellipsis else TextOverflow.Clip
                            )
                            Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                        DropdownMenu(expanded = showSectionMenu, onDismissRequest = { showSectionMenu = false }) {
                            ModelsSection.entries.forEach { tab ->
                                DropdownMenuItem(
                                    text = { Text(if (ar) tab.labelAr else tab.labelEn) },
                                    onClick = { changeSection(tab) },
                                    modifier = Modifier.testTag(tab.tag).semantics { selected = section == tab }
                                )
                            }
                        }
                    }
                    if (section == ModelsSection.PROVIDERS) {
                        OutlinedButton(
                            onClick = { showStatusDetails = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f).heightIn(min = DesignTokens.MinimumTouchTarget)
                                .testTag("provider_status_details")
                                .semantics {
                                    liveRegion = LiveRegionMode.Polite
                                    contentDescription = if (ar) "حالة المزود: $statusLabel. عرض التفاصيل"
                                        else "Provider status: $statusLabel. Show details"
                                }
                        ) {
                            if (fontScale <= 1.3f) {
                                Icon(Icons.Default.Info, contentDescription = null, tint = statusColor,
                                    modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = statusColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    ModelsSection.entries.forEach { tab ->
                        FilterChip(
                            selected = section == tab,
                            onClick = { changeSection(tab) },
                            label = { Text(if (ar) tab.labelAr else tab.labelEn) },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget).testTag(tab.tag)
                        )
                    }
                }
            }
        }
        key(section) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth().testTag("models_screen_list"),
        contentPadding = PaddingValues(horizontal = DesignTokens.ScreenHorizontalPadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Section Header: On-Device Edge Models
        if (section != ModelsSection.PROVIDERS) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (section == ModelsSection.INSTALLED) {
                            if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models"
                        } else if (ar) "نماذج محلية متاحة" else "Available local models",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    if (inlineMemoryFilter) memoryFilter()
                    IconButton(
                        onClick = onRefreshModels,
                        modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = if (ar) "تحديث قائمة النماذج" else "Refresh model list",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                if (section == ModelsSection.INSTALLED) {
                OutlinedButton(
                    onClick = { localModelPicker.launch(arrayOf("*/*")) },
                    shape = DesignTokens.PrimaryButtonShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = DesignTokens.MinimumTouchTarget)
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (ar) "استيراد نموذج من الجهاز (.gguf / .litertlm)"
                        else "Local File Import (.gguf / .litertlm)"
                    )
                }
                } else {
                    Text(
                        if (ar) "تابع التنزيلات في قسم النماذج المثبّتة." else "Track downloads under Installed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ModelRuntimeFilterTab.entries.forEach { tab ->
                        FilterChip(
                            selected = selectedRuntimeTab == tab,
                            onClick = { selectedRuntimeTab = tab },
                            label = { Text(if (ar) tab.labelAr else tab.labelEn) },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        )
                    }
                }
                if (!inlineMemoryFilter) memoryFilter()
            }
        }

        // Online discovery is separate from installed files.
        if (section == ModelsSection.DISCOVER) {
        item(key = "hf_discovery") {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "بحث مباشر في Hugging Face (GGUF)" else "Search Hugging Face (GGUF)",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    val searchField: @Composable (Modifier) -> Unit = { fieldModifier ->
                        OutlinedTextField(
                            colors = DesignTokens.outlinedFormFieldColors(),
                            value = hfQuery,
                            onValueChange = { hfQuery = it },
                            label = { Text(if (ar) "ابحث عن نموذج (مثل Qwen3.5)" else "Search model (e.g. Qwen3.5)") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = fieldModifier
                        )
                    }
                    val searchAction: @Composable () -> Unit = {
                        Button(
                            onClick = {
                                val q = hfQuery.trim()
                                if (q.isNotEmpty() && !hfSearching) {
                                    hfSearching = true
                                    hfError = null
                                    selectedRepoId = null
                                    repoFiles = emptyList()
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            ModelCatalog.searchHuggingFaceRepos(q)
                                        }
                                        hfSearching = false
                                        res.fold(
                                            onSuccess = { hfRepos = it },
                                            onFailure = { hfError = it.message ?: "Search failed" }
                                        )
                                    }
                                }
                            },
                            enabled = hfQuery.isNotBlank() && !hfSearching,
                            shape = DesignTokens.CompactButtonShape,
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            if (hfSearching) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(if (ar) "جارٍ البحث" else "Searching")
                            } else {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (ar) "بحث" else "Search")
                            }
                        }
                    }
                    if (stackSearchActions) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.End
                        ) {
                            searchField(Modifier.fillMaxWidth())
                            searchAction()
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            searchField(Modifier.weight(1f))
                            searchAction()
                        }
                    }

                    hfError?.let { err ->
                        Spacer(Modifier.height(8.dp))
                        LtrCodeBlock(text = err, borderColor = MaterialTheme.colorScheme.error)
                    }

                    if (hfRepos.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        hfRepos.forEach { repo ->
                            val isSelected = selectedRepoId == repo.repoId
                            Surface(
                                onClick = {
                                    selectedRepoId = repo.repoId
                                    loadingFiles = true
                                    repoFiles = emptyList()
                                    hfError = null
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            ModelCatalog.listHuggingFaceGgufFiles(repo.repoId)
                                        }
                                        loadingFiles = false
                                        res.fold(
                                            onSuccess = { repoFiles = it },
                                            onFailure = { hfError = it.message ?: "Failed to list GGUF files" }
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                border = if (isSelected) BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.primary)
                                    else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                                    .heightIn(min = DesignTokens.MinimumTouchTarget)
                                    .semantics { selected = isSelected }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = repo.repoId,
                                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Column(horizontalAlignment = Alignment.End) {
                                        Icon(
                                            Icons.Default.Download,
                                            contentDescription = if (ar) "التنزيلات" else "Downloads",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = repo.downloads.toString(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (loadingFiles) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    if (repoFiles.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = if (ar) "ملفات GGUF في $selectedRepoId:" else "GGUF files in $selectedRepoId:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        repoFiles.forEach { fileItem ->
                            val sizeGb = String.format(Locale.US, "%.2f GB", fileItem.sizeBytes / (1024.0 * 1024.0 * 1024.0))
                            val details: @Composable (Modifier) -> Unit = { detailsModifier ->
                                Column(modifier = detailsModifier) {
                                    Text(
                                        text = fileItem.filename,
                                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = sizeGb,
                                        style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            val download: @Composable () -> Unit = {
                                OutlinedButton(
                                    onClick = { onDownloadCustomModel(fileItem) },
                                    shape = DesignTokens.CompactButtonShape,
                                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (ar) "تنزيل" else "Download", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (stackSearchActions) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    horizontalAlignment = Alignment.End
                                ) {
                                    details(Modifier.fillMaxWidth())
                                    download()
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    details(Modifier.weight(1f))
                                    download()
                                }
                            }
                        }
                    }
                }
            }
        }

        }

        if (section != ModelsSection.PROVIDERS) {
            if (filteredModels.isEmpty()) {
                item(key = "local_empty") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (selectedTier != null || selectedRuntimeTab != ModelRuntimeFilterTab.ALL) {
                                if (ar) "لا توجد نماذج تطابق التصفية" else "No models match these filters"
                            } else if (section == ModelsSection.INSTALLED) {
                                if (ar) "لا توجد نماذج مثبّتة أو تنزيلات" else "No installed models or downloads"
                            } else if (ar) "لا توجد نماذج متاحة في الكتالوج" else "No available catalog models",
                            modifier = Modifier.testTag("models_local_empty"),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (section == ModelsSection.INSTALLED &&
                            selectedTier == null && selectedRuntimeTab == ModelRuntimeFilterTab.ALL) {
                            TextButton(onClick = { changeSection(ModelsSection.DISCOVER) }) {
                                Text(if (ar) "استكشاف النماذج" else "Browse models")
                            }
                        }
                    }
                }
            }
        items(filteredModels, key = { it.release.filename }) { model ->
            EdgeModelCard(
                model = model,
                activeEngine = state.executionEngine,
                isArabic = ar,
                onDownload = { onDownloadModel(model) },
                onPause = { onPauseModel(model) },
                onResume = { onResumeModel(model) },
                onCancel = { onCancelModel(model) },
                onActivate = { onActivateModel(model) },
                onDelete = { onDeleteModel(model) }
            )
        }

        }

        // Cloud configuration is separate from the local model inventory.
        if (section == ModelsSection.PROVIDERS) {
        item(key = "cloud_provider") {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Cloud,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "المزودون السحابيون و Ollama" else "Cloud & Ollama Providers",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(8.dp))

                    Box {
                        OutlinedButton(
                            onClick = { showProviderMenu = true },
                            modifier = Modifier.testTag("provider_picker").fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(
                                if (selectedPreset == null || selectedPreset.id == "LOCAL_GGUF") {
                                    if (ar) "اختر المزود" else "Choose provider"
                                } else if (ar) selectedPreset.displayNameAr else selectedPreset.displayName,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                        DropdownMenu(expanded = showProviderMenu, onDismissRequest = { showProviderMenu = false }) {
                            ProviderCatalog.PRESETS.filter { it.id != "LOCAL_GGUF" }.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text(if (ar) preset.displayNameAr else preset.displayName) },
                                    modifier = Modifier.testTag("provider_option_" + preset.id),
                                    onClick = {
                                        showProviderMenu = false
                                        onSelectPreset(preset)
                                    }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        colors = DesignTokens.outlinedFormFieldColors(),
                        value = state.apiBaseUrl,
                        onValueChange = { state.apiBaseUrl = it },
                        label = { Text(if (ar) "رابط API الأساسي" else "API Base URL") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("provider_base_url").fillMaxWidth()
                    )
                    if (selectedPreset?.id == "OLLAMA") {
                        Text(
                            if (ar) "HTTP دون مفتاح مسموح فقط على الجهاز نفسه. تتطلب الشبكة المحلية HTTPS."
                            else "Keyless HTTP is allowed only on this device. LAN servers require HTTPS.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        colors = DesignTokens.outlinedFormFieldColors(),
                        value = state.apiModel,
                        onValueChange = { state.apiModel = it },
                        label = { Text(if (ar) "اسم النموذج" else "Model ID") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.testTag("provider_model_id").fillMaxWidth()
                    )
                    if (selectedPreset?.requiresApiKey != false || selectedPreset?.id == "OLLAMA") {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            colors = DesignTokens.outlinedFormFieldColors(),
                            value = state.apiKey,
                            onValueChange = { state.apiKey = it },
                            label = { Text(if (selectedPreset?.requiresApiKey == false) { if (ar) "مفتاح API (اختياري، HTTPS فقط)" else "API Key (optional, HTTPS only)" } else { if (ar) "مفتاح API" else "API Key" }) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (state.inferenceSource == InferenceSource.OPENAI_COMPAT && !state.storedCloudVerified) {
                        Text(if (ar) "المزوّد الحالي مُفعّل من إصدار سابق دون تحقق. اختبره قبل التفعيل مجددًا." else "Current provider was activated by an older version without verification. Test it before reactivation.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (ar) "الاختبار يرسل طلبًا قصيرًا إلى المزود وقد يستهلك من حصتك. يظل النموذج الحالي نشطًا حتى التفعيل."
                        else "Test sends a short request to the provider and may use your quota. Your current model stays active until activation.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            discoveringModels = true
                            discoveredModels = emptyList()
                            discoveryHasMore = false
                            discoverError = null
                            showProviderModelPicker = false
                            val revision = state.providerDiscoveryRevision
                            discoveryResultRevision = revision
                            val client = CloudApiClient(
                                baseUrl = state.apiBaseUrl.trim(),
                                model = state.apiModel.trim(),
                                apiKey = state.apiKey.trim()
                            )
                            scope.launch {
                                try {
                                    val res = withContext(Dispatchers.IO) { client.fetchModelCatalog() }
                                    if (revision == state.providerDiscoveryRevision) {
                                        res.onSuccess { catalog ->
                                            discoveredModels = catalog.modelIds
                                            discoveryHasMore = catalog.hasMore
                                            if (catalog.modelIds.isEmpty() && !catalog.hasMore) {
                                                discoverError = if (ar) "لم يُرجع المزود أي نماذج." else "Provider returned no models."
                                            } else if (catalog.modelIds.isNotEmpty()) {
                                                providerModelQuery = ""
                                                showProviderModelPicker = true
                                            }
                                        }.onFailure { err ->
                                            discoverError = providerErrorMessage(err, ar)
                                        }
                                    }
                                } finally {
                                    discoveringModels = false
                                }
                            }
                        },
                        enabled = !discoveringModels && state.apiBaseUrl.isNotBlank() &&
                            validCloudPreset &&
                            (selectedPreset?.requiresApiKey != true || state.apiKey.isNotBlank()),
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier
                            .testTag("provider_discover")
                            .fillMaxWidth()
                            .heightIn(min = DesignTokens.MinimumTouchTarget)
                    ) {
                        Text(
                            if (discoveringModels) {
                                if (ar) "جارٍ اكتشاف النماذج…" else "Discovering models…"
                            } else {
                                if (ar) "اكتشاف النماذج" else "Discover models"
                            }
                        )
                    }

                    if (discoveryCurrent && !discoverError.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = discoverError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    if (discoveryCurrent && discoveryHasMore) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (ar) "هذه الصفحة لا تشمل كل النماذج. يمكنك إدخال اسم نموذج آخر يدويًا ثم اختبار المحادثة."
                            else "This page does not include every model. You can enter another model ID manually, then test chat.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (discoveryCurrent && discoveredModels.isNotEmpty()) {
                        TextButton(
                            onClick = { providerModelQuery = ""; showProviderModelPicker = true },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (ar) "اختر من ${discoveredModels.size} نموذجًا معروضًا" else "Choose from ${discoveredModels.size} returned models")
                        }
                        if (showProviderModelPicker) {
                            val matching = remember(discoveredModels, providerModelQuery) {
                                discoveredModels.filter { it.contains(providerModelQuery.trim(), ignoreCase = true) }
                            }
                            AlertDialog(
                                onDismissRequest = { showProviderModelPicker = false },
                                title = { Text(if (ar) "اختر نموذجًا" else "Choose a model") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedTextField(
                                            colors = DesignTokens.outlinedFormFieldColors(),
                                            value = providerModelQuery,
                                            onValueChange = { providerModelQuery = it },
                                            label = { Text(if (ar) "بحث" else "Search") },
                                            singleLine = true,
                                            modifier = Modifier.testTag("provider_model_search").fillMaxWidth()
                                        )
                                        LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                                            items(matching, key = { it }) { modelId ->
                                                TextButton(
                                                    onClick = {
                                                        state.apiModel = modelId
                                                        showProviderModelPicker = false
                                                    },
                                                    modifier = Modifier.testTag("provider_model_option_" + modelId).fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                                                ) {
                                                    Text(modelId, style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content))
                                                }
                                            }
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = { showProviderModelPicker = false }) {
                                        Text(if (ar) "إغلاق" else "Close")
                                    }
                                }
                            )
                        }
                    }

                }
            }
        }
        }
    }
        }
        // Keep the only two provider submit controls outside the scrolling
        // form so input focus/IME reflow cannot clip them at a list edge.
        // The weighted form yields space; labels may wrap at large text sizes.
        if (section == ModelsSection.PROVIDERS) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().testTag("provider_submit_footer")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(
                        horizontal = DesignTokens.ScreenHorizontalPadding, vertical = 4.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            finishProviderEditing()
                            onSaveCloudConfig()
                        },
                        enabled = state.canActivateProvider,
                        shape = DesignTokens.PrimaryButtonShape,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = DesignTokens.MinimumTouchTarget)
                            .testTag("provider_activate")
                    ) {
                        Text(if (ar) "حفظ وتفعيل" else "Save & Activate")
                    }
                    OutlinedButton(
                        onClick = {
                            finishProviderEditing()
                            onTestConnection()
                        },
                        enabled = !state.isTestingConnection && validCloudPreset && state.apiModel.isNotBlank() &&
                            state.apiBaseUrl.isNotBlank() && (selectedPreset?.requiresApiKey != true || state.apiKey.isNotBlank()),
                        shape = DesignTokens.PrimaryButtonShape,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = DesignTokens.MinimumTouchTarget)
                            .testTag("provider_test")
                    ) {
                        Text(if (ar) "اختبار المحادثة" else "Test chat")
                    }
                }
            }
            if (showStatusDetails) {
                AlertDialog(
                    onDismissRequest = { showStatusDetails = false },
                    title = { Text(if (ar) "حالة المزود" else "Provider status") },
                    text = {
                        Column(
                            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(statusLabel, style = MaterialTheme.typography.titleSmall, color = statusColor)
                            Text(
                                text = statusMessage,
                                modifier = Modifier.testTag("provider_test_status"),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = { showStatusDetails = false },
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                                .testTag("provider_status_close")
                        ) {
                            Text(if (ar) "إغلاق" else "Close")
                        }
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EdgeModelCard(
    model: ModelCardState,
    activeEngine: String,
    isArabic: Boolean,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onActivate: () -> Unit,
    onDelete: () -> Unit
) {
    val filename = model.release.filename
    val catalogEntry = ModelCatalog.findByFilename(filename)
    val runtime = ModelRuntimeType.fromFilename(filename)
    val runtimeTag = if (runtime == ModelRuntimeType.LITERT_LM) "LiteRT-LM" else "GGUF"
    val displayName = catalogEntry?.displayName ?: filename
    var confirmRemoval by remember(filename) { mutableStateOf(false) }
    var expandedDescription by remember(filename) { mutableStateOf(false) }
    var descriptionOverflow by remember(filename) { mutableStateOf(false) }
    val largeText = LocalDensity.current.fontScale > 1.3f
    val sizeMb = model.release.sizeBytes / (1024.0 * 1024.0)
    val sizeLabel = if (sizeMb >= 1000.0) {
        String.format(Locale.US, "%.2f GB", sizeMb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f MB", sizeMb)
    }
    val subtitleText = catalogEntry?.description
        ?: model.release.description
        ?: filename
    val metaLine = catalogEntry?.badges
        ?.filterNot { badge ->
            badge.contains("GGUF", ignoreCase = true) ||
                badge.contains("LiteRT", ignoreCase = true) ||
                badge.endsWith(" Context", ignoreCase = true)
        }
        ?.take(3)
        ?.joinToString(" · ")
        ?.ifBlank { sizeLabel }
        ?: sizeLabel

    val statusLabel = when (model.status) {
        DownloadStatus.DOWNLOADING -> if (isArabic) "جارٍ التنزيل" else "Downloading"
        DownloadStatus.PAUSED -> if (isArabic) "متوقف مؤقتًا" else "Paused"
        DownloadStatus.VERIFYING -> if (isArabic) "جارٍ التحقق" else "Verifying"
        DownloadStatus.ERROR -> if (isArabic) "تعذّر التنزيل" else "Download failed"
        else -> when {
            model.isActive -> if (isArabic) "محدّد" else "Selected"
            model.isDownloaded -> if (isArabic) "مثبّت" else "Installed"
            model.status == DownloadStatus.COMPLETED -> if (isArabic) "حدّث الحالة" else "Refresh local status"
            model.errorMessage != null -> if (isArabic) "يتطلب مراجعة" else "Needs attention"
            else -> if (isArabic) "متاح" else "Available"
        }
    }
    val catalogContext = catalogEntry?.contextLength?.takeIf { it > 0 }
    val hasTechnicalDetails = metaLine != sizeLabel || catalogContext != null

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (model.isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
            else MaterialTheme.colorScheme.surface,
        border = if (model.isActive) BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.primary)
            else null,
        modifier = Modifier.fillMaxWidth().testTag("models_item_$filename")
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (runtime == ModelRuntimeType.LITERT_LM) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ) {
                    Text(
                        text = runtimeTag,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = if (runtime == ModelRuntimeType.LITERT_LM) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (model.isActive) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Keep short summaries compact, while making any truncated model details
            // reachable at every font size.
            Text(
                text = subtitleText,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expandedDescription) Int.MAX_VALUE else if (largeText) 4 else 2,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { result ->
                    if (!expandedDescription) descriptionOverflow = result.hasVisualOverflow
                }
            )
            if (descriptionOverflow || expandedDescription || hasTechnicalDetails) {
                TextButton(
                    onClick = { expandedDescription = !expandedDescription },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                ) {
                    Text(
                        if (expandedDescription) {
                            if (isArabic) "عرض أقل" else "Show less"
                        } else {
                            if (isArabic) "عرض المزيد" else "Show more"
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }

            if (model.status == DownloadStatus.DOWNLOADING || model.status == DownloadStatus.PAUSED || model.status == DownloadStatus.VERIFYING) {
                LinearProgressIndicator(
                    progress = { (model.progressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                LtrTechnicalBanner(
                    text = "${model.progressPercent}% · ${String.format(Locale.US, "%.2f MB/s", model.speedMBps)} · ETA ${model.etaSeconds}s"
                )
            }

            model.errorMessage?.let { err ->
                LtrCodeBlock(text = err, borderColor = MaterialTheme.colorScheme.error)
            }

            if (expandedDescription && metaLine != sizeLabel) {
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            catalogContext?.takeIf { expandedDescription }?.let { catalogContext ->
                val count = String.format(Locale.US, "%,d", catalogContext)
                Text(
                    text = if (isArabic) "السياق حسب الكتالوج: $count رمز" else "Catalog context: $count tokens",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // Let controls wrap instead of compressing their touch targets on compact displays.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                when {
                    model.status == DownloadStatus.DOWNLOADING -> {
                        OutlinedButton(
                            onClick = onPause,
                            shape = DesignTokens.CompactButtonShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "إيقاف" else "Pause", style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "إلغاء" else "Cancel", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    model.release.expectedSha256 != null && model.status == DownloadStatus.VERIFYING -> {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "\u0625\u0644\u063a\u0627\u0621" else "Cancel", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    model.status == DownloadStatus.PAUSED -> {
                        Button(
                            onClick = onResume,
                            shape = DesignTokens.CompactButtonShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "استئناف" else "Resume", style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "إلغاء" else "Cancel", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    model.isDownloaded -> {
                        IconButton(
                            onClick = { confirmRemoval = true },
                            modifier = Modifier.size(DesignTokens.MinimumTouchTarget)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = if (isArabic) "حذف النموذج: $displayName" else "Delete model: $displayName",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        if (!model.isActive) {
                            Button(
                                onClick = onActivate,
                                shape = DesignTokens.CompactButtonShape,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                                    .testTag("models_activate_$filename")
                            ) {
                                Text(if (isArabic) "تحميل" else "Load", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    model.release.downloadUrl.isNotBlank() -> {
                        Button(
                            onClick = onDownload,
                            shape = DesignTokens.CompactButtonShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget).testTag("models_download_$filename")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (isArabic) "تنزيل" else "Download", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    if (confirmRemoval && model.isDownloaded) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text(if (isArabic) "حذف النموذج من الجهاز؟" else "Remove model from this device?") },
            text = { Text(displayName) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoval = false
                    onDelete()
                }) {
                    Text(if (isArabic) "حذف النموذج" else "Remove model", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoval = false }) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
            }
        )
    }
}
