package com.silentexec.android.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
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
import com.silentexec.android.nlp.ProviderCatalog
import com.silentexec.android.nlp.ProviderPreset
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.components.LtrCodeBlock
import com.silentexec.android.ui.components.LtrTechnicalBanner
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors
import java.util.Locale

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
    var hfQuery by remember { mutableStateOf("") }
    var hfSearching by remember { mutableStateOf(false) }
    var hfError by remember { mutableStateOf<String?>(null) }
    var hfRepos by remember { mutableStateOf<List<HfRepoSummary>>(emptyList()) }
    var selectedRepoId by remember { mutableStateOf<String?>(null) }
    var repoFiles by remember { mutableStateOf<List<ModelReleaseItem>>(emptyList()) }
    var loadingFiles by remember { mutableStateOf(false) }

    val filteredModels = remember(state.models.toList(), selectedTier) {
        if (selectedTier == null) {
            state.models
        } else {
            state.models.filter { m ->
                ModelCatalog.findByFilename(m.release.filename)?.ramTier == selectedTier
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
        // Section Header: On-Device Edge Models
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
                IconButton(onClick = onRefreshModels) {
                    Icon(Icons.Default.Refresh, contentDescription = null)
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { localModelPicker.launch(arrayOf("*/*")) },
                shape = DesignTokens.PrimaryButtonShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(DesignTokens.PrimaryButtonHeight)
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (ar) "استيراد نموذج من الجهاز (.gguf / .litertlm)"
                    else "Local File Import (.gguf / .litertlm)"
                )
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = selectedTier == null,
                    onClick = { selectedTier = null },
                    label = { Text(if (ar) "الكل" else "All") }
                )
                RamTier.entries.forEach { tier ->
                    FilterChip(
                        selected = selectedTier == tier,
                        onClick = { selectedTier = tier },
                        label = { Text(if (ar) tier.labelAr else tier.labelEn) }
                    )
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
private fun EdgeModelCard(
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
    val isDefaultRecommended = catalogEntry?.isDefaultRecommended ?: filename.contains("Qwen3.5-2B", ignoreCase = true)
    val ramReq = catalogEntry?.let { if (isArabic) it.ramTier.labelAr else it.ramTier.labelEn } ?: when {
        filename.contains("4B", ignoreCase = true) -> "RAM ≥ 6 GB"
        filename.contains("2B", ignoreCase = true) || filename.contains("2.6B", ignoreCase = true) -> "RAM ≥ 3 GB"
        filename.contains("1.7B", ignoreCase = true) -> "RAM ≥ 2.5 GB"
        else -> "RAM ≥ 1.5 GB"
    }
    val sizeGb = String.format(Locale.US, "%.2f GB", model.release.sizeBytes / (1024.0 * 1024.0 * 1024.0))

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (model.isActive) 1.5.dp else 1.dp,
            color = if (model.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                LtrTechnicalBanner(
                    text = filename,
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (isDefaultRecommended) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SilentExecColors.Success.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = if (isArabic) "موصى به (افتراضي)" else "Recommended",
                            style = MaterialTheme.typography.labelMedium,
                            color = SilentExecColors.Success,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            model.release.description?.let { desc ->
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                LtrTechnicalBanner(text = sizeGb)
                LtrTechnicalBanner(text = ramReq)
                catalogEntry?.badges?.forEach { badge ->
                    LtrTechnicalBanner(
                        text = badge,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
                LtrTechnicalBanner(
                    text = activeEngine,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
                if (model.isDownloaded) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = SilentExecColors.Success,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (isArabic) "تم التحقق SHA-256" else "SHA-256 Verified",
                            style = MaterialTheme.typography.labelMedium,
                            color = SilentExecColors.Success
                        )
                    }
                }
            }

            if (model.status == DownloadStatus.DOWNLOADING || model.status == DownloadStatus.PAUSED || model.status == DownloadStatus.VERIFYING) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { (model.progressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(4.dp))
                LtrTechnicalBanner(
                    text = "${model.progressPercent}% · ${String.format(Locale.US, "%.2f MB/s", model.speedMBps)} · ETA ${model.etaSeconds}s"
                )
            }

            model.errorMessage?.let { err ->
                Spacer(Modifier.height(8.dp))
                LtrCodeBlock(text = err, borderColor = SilentExecColors.Error)
            }

            Spacer(Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when {
                    model.status == DownloadStatus.DOWNLOADING -> {
                        OutlinedButton(onClick = onPause) {
                            Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isArabic) "إيقاف مؤقت" else "Pause")
                        }
                        TextButton(onClick = onCancel) {
                            Text(if (isArabic) "إلغاء" else "Cancel", color = SilentExecColors.Error)
                        }
                    }
                    model.status == DownloadStatus.PAUSED -> {
                        Button(onClick = onResume) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (isArabic) "استئناف" else "Resume")
                        }
                        TextButton(onClick = onCancel) {
                            Text(if (isArabic) "إلغاء" else "Cancel", color = SilentExecColors.Error)
                        }
                    }
                    model.isDownloaded -> {
                        Button(
                            onClick = onActivate,
                            enabled = !model.isActive
                        ) {
                            Text(
                                if (model.isActive) {
                                    if (isArabic) "نشط ✓" else "Active ✓"
                                } else {
                                    if (isArabic) "تفعيل" else "Activate"
                                }
                            )
                        }
                        IconButton(onClick = onDelete) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = if (isArabic) "حذف" else "Delete",
                                tint = SilentExecColors.Error
                            )
                        }
                    }
                    else -> {
                        Button(onClick = onDownload) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isArabic) "تنزيل" else "Download")
                        }
                    }
                }
            }
        }
    }
}
