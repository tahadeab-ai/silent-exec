package com.silentexec.android.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.ProviderCatalog
import com.silentexec.android.nlp.ProviderPreset
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.components.LtrCodeBlock
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors
import java.util.Locale

private enum class ModelRuntimeFilterTab(val labelEn: String, val labelAr: String) {
    ALL("All", "الكل"),
    GGUF("GGUF", "GGUF"),
    LITERT_LM("LiteRT-LM", "LiteRT-LM"),
    CLOUD_LAN("Cloud & LAN", "سحابي / LAN")
}

@OptIn(ExperimentalLayoutApi::class)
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
    val scope = rememberCoroutineScope()

    val localModelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportLocalModel(uri)
    }

    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var discoveringModels by remember { mutableStateOf(false) }
    var discoverError by remember { mutableStateOf<String?>(null) }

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

    val filteredModels = remember(state.models.toList(), selectedTier, selectedRuntimeTab) {
        if (selectedRuntimeTab == ModelRuntimeFilterTab.CLOUD_LAN) {
            emptyList()
        } else {
            state.models.filter { m ->
                val runtime = ModelRuntimeType.fromFilename(m.release.filename)
                val runtimeMatch = when (selectedRuntimeTab) {
                    ModelRuntimeFilterTab.ALL -> true
                    ModelRuntimeFilterTab.GGUF -> runtime == ModelRuntimeType.LLAMA_CPP
                    ModelRuntimeFilterTab.LITERT_LM -> runtime == ModelRuntimeType.LITERT_LM
                    ModelRuntimeFilterTab.CLOUD_LAN -> false
                }
                val tierMatch = selectedTier == null ||
                    ModelCatalog.findByFilename(m.release.filename)?.ramTier == selectedTier
                runtimeMatch && tierMatch
            }
        }
    }

    val configuration = LocalConfiguration.current
    val inlineMemoryFilter = configuration.screenWidthDp >= 520 &&
        configuration.screenHeightDp in 1..400
    val memoryFilter: @Composable () -> Unit = {
        Box {
            val tierLabel = selectedTier?.let { if (ar) it.labelAr else it.labelEn }
                ?: if (ar) "الكل" else "All"
            TextButton(
                onClick = { showRamMenu = true },
                modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            ) {
                Text(if (ar) "الذاكرة: $tierLabel" else "Memory: $tierLabel")
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(16.dp))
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

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = if (ar) "النماذج" else "Models",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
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
        }

        // Section Header: On-Device Edge Models
        if (selectedRuntimeTab != ModelRuntimeFilterTab.CLOUD_LAN) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (ar) "النماذج المحلية (بدون إنترنت)" else "On-Device Edge Models",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    if (inlineMemoryFilter) memoryFilter()
                    IconButton(onClick = onRefreshModels) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = if (ar) "تحديث قائمة النماذج" else "Refresh model list"
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { localModelPicker.launch(arrayOf("*/*")) },
                    shape = DesignTokens.PrimaryButtonShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = DesignTokens.MinimumTouchTarget)
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (ar) "استيراد نموذج من الجهاز (.gguf / .litertlm)"
                        else "Local File Import (.gguf / .litertlm)"
                    )
                }
                if (!inlineMemoryFilter) memoryFilter()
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

        // Live Hugging Face GGUF Search Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "بحث مباشر في Hugging Face (GGUF)" else "Search Hugging Face (GGUF)",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = hfQuery,
                            onValueChange = { hfQuery = it },
                            label = { Text(if (ar) "ابحث عن نموذج (مثل Qwen3.5)" else "Search model (e.g. Qwen3.5)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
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
                            enabled = hfQuery.isNotBlank() && !hfSearching
                        ) {
                            if (hfSearching) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text(if (ar) "بحث" else "Search")
                            }
                        }
                    }

                    hfError?.let { err ->
                        Spacer(Modifier.height(8.dp))
                        LtrCodeBlock(text = err, borderColor = SilentExecColors.Error)
                    }

                    if (hfRepos.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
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
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = repo.repoId,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = "⬇ ${repo.downloads}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    if (loadingFiles) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    if (repoFiles.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = if (ar) "ملفات GGUF في $selectedRepoId:" else "GGUF files in $selectedRepoId:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        repoFiles.forEach { fileItem ->
                            val sizeGb = String.format(Locale.US, "%.2f GB", fileItem.sizeBytes / (1024.0 * 1024.0 * 1024.0))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = fileItem.filename,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = sizeGb,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(
                                    onClick = { onDownloadCustomModel(fileItem) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (ar) "تنزيل" else "Download", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Cloud & Ollama Providers Card
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Cloud,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ar) "المزودون السحابيون و Ollama" else "Cloud & Ollama Providers",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ProviderCatalog.PRESETS.filter { it.id != "LOCAL_GGUF" }.forEach { preset ->
                            FilterChip(
                                selected = state.selectedPresetId == preset.id,
                                onClick = { onSelectPreset(preset) },
                                label = {
                                    Text(if (ar) preset.displayNameAr else preset.displayName)
                                }
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = state.apiBaseUrl,
                        onValueChange = { state.apiBaseUrl = it },
                        label = { Text(if (ar) "رابط API الأساسي" else "API Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.apiModel,
                        onValueChange = { state.apiModel = it },
                        label = { Text(if (ar) "اسم النموذج" else "Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (selectedPreset?.requiresApiKey != false) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = state.apiKey,
                            onValueChange = { state.apiKey = it },
                            label = { Text(if (ar) "مفتاح API" else "API Key") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onSaveCloudConfig,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(DesignTokens.PrimaryButtonHeight)
                        ) {
                            Text(if (ar) "حفظ وتفعيل" else "Save & Activate")
                        }
                        OutlinedButton(
                            onClick = onTestConnection,
                            enabled = !state.isTestingConnection,
                            shape = DesignTokens.PrimaryButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(DesignTokens.PrimaryButtonHeight)
                        ) {
                            Text(if (ar) "اختبار" else "Test")
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            discoveringModels = true
                            discoverError = null
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    CloudApiClient(
                                        baseUrl = state.apiBaseUrl,
                                        model = state.apiModel,
                                        apiKey = state.apiKey
                                    ).fetchModels()
                                }
                                discoveringModels = false
                                res.onSuccess { list ->
                                    discoveredModels = list
                                    if (list.isEmpty()) {
                                        discoverError = if (ar) "لم يتم العثور على نماذج في /v1/models" else "No models returned by /v1/models"
                                    }
                                }.onFailure { err ->
                                    discoverError = err.message ?: "Discovery failed"
                                }
                            }
                        },
                        enabled = !discoveringModels && state.apiBaseUrl.isNotBlank(),
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(DesignTokens.PrimaryButtonHeight)
                    ) {
                        Text(
                            if (discoveringModels) {
                                if (ar) "جارٍ اكتشاف النماذج..." else "Discovering /v1/models..."
                            } else {
                                if (ar) "اكتشاف النماذج المتاحة (/v1/models)" else "Discover Models (/v1/models)"
                            }
                        )
                    }

                    if (!discoverError.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = discoverError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = SilentExecColors.Error
                        )
                    }

                    if (discoveredModels.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            discoveredModels.take(16).forEach { modelId ->
                                FilterChip(
                                    selected = state.apiModel == modelId,
                                    onClick = { state.apiModel = modelId },
                                    label = { Text(modelId, maxLines = 1) }
                                )
                            }
                        }
                    }

                    state.connectionTestMessage?.let { msg ->
                        Spacer(Modifier.height(10.dp))
                        LtrCodeBlock(text = msg)
                    }
                }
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

    Card(
        shape = DesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (model.isActive) 1.25.dp else DesignTokens.HairlineBorder,
            color = if (model.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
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
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Keep short catalog summaries legible on compact screens without letting
            // unusually long release notes dominate the card.
            Text(
                text = subtitleText,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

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
                LtrCodeBlock(text = err, borderColor = SilentExecColors.Error)
            }

            Text(
                text = metaLine,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            catalogEntry?.contextLength?.takeIf { it > 0 }?.let { catalogContext ->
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
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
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
                            Text(if (isArabic) "إلغاء" else "Cancel", color = SilentExecColors.Error)
                        }
                    }
                    model.release.expectedSha256 != null && model.status == DownloadStatus.VERIFYING -> {
                        Text(
                            if (isArabic) "\u062c\u0627\u0631\u064d \u0627\u0644\u062a\u062d\u0642\u0642" else "Verifying",
                            style = MaterialTheme.typography.labelMedium
                        )
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(if (isArabic) "\u0625\u0644\u063a\u0627\u0621" else "Cancel", color = SilentExecColors.Error)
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
                            Text(if (isArabic) "إلغاء" else "Cancel", color = SilentExecColors.Error)
                        }
                    }
                    model.isDownloaded -> {
                        IconButton(
                            onClick = { confirmRemoval = true },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = if (isArabic) "حذف النموذج: $displayName" else "Delete model: $displayName",
                                tint = SilentExecColors.Error,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Button(
                            onClick = onActivate,
                            enabled = !model.isActive,
                            shape = DesignTokens.CompactButtonShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Text(
                                text = if (model.isActive) {
                                    if (isArabic) "نشط ✓" else "Active ✓"
                                } else {
                                    if (isArabic) "تحميل" else "Load"
                                },
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    model.release.downloadUrl.isNotBlank() -> {
                        Button(
                            onClick = onDownload,
                            shape = DesignTokens.CompactButtonShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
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
