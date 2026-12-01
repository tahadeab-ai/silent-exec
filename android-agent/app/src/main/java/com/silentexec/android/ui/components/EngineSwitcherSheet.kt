package com.silentexec.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.theme.SilentExecColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EngineSwitcherSheet(
    state: AgentUiState,
    onSelectLocal: () -> Unit,
    onSelectCloud: () -> Unit,
    onOpenModelsTab: () -> Unit,
    onDismiss: () -> Unit
) {
    val ar = state.isArabic
    val isLocal = state.inferenceSource == InferenceSource.OFFLINE
    val isCloud = state.inferenceSource == InferenceSource.OPENAI_COMPAT

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (ar) "تبديل محرك الذكاء الاصطناعي" else "Switch AI Engine",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = if (ar) {
                    "اختر بين التشغيل المحلي للخصوصية أو السحابي للمهام الطويلة متعددة الخطوات"
                } else {
                    "Choose Local for offline privacy or Cloud for long multi-step background tasks"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Cloud Option (Recommended for multi-step background tasks)
            Card(
                onClick = {
                    onSelectCloud()
                    onDismiss()
                },
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isCloud) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                ),
                border = BorderStroke(
                    width = if (isCloud) 2.dp else 1.dp,
                    color = if (isCloud) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (ar) "السحابي (Cloud API)" else "Cloud Provider",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = SilentExecColors.Success.copy(alpha = 0.16f)
                            ) {
                                Text(
                                    text = if (ar) "موصى به للمهام الطويلة" else "Recommended for Agent",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SilentExecColors.Success,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        LtrTechnicalBanner(
                            text = "${state.selectedPresetId} · ${state.apiModel.ifBlank { "gemini-2.5-flash" }}"
                        )
                        if (state.apiKey.isBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (ar) "ملاحظة: يلزم إدخال مفتاح API من تبويب النماذج" else "Note: Configure API key in Models tab",
                                style = MaterialTheme.typography.bodySmall,
                                color = SilentExecColors.Warning
                            )
                        }
                    }
                    if (isCloud) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Local Option (llama.cpp)
            Card(
                onClick = {
                    onSelectLocal()
                    onDismiss()
                },
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isLocal) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                ),
                border = BorderStroke(
                    width = if (isLocal) 2.dp else 1.dp,
                    color = if (isLocal) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = SilentExecColors.Success,
                        modifier = Modifier.size(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (ar) "محلي (llama.cpp)" else "Local Model (llama.cpp)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = if (ar) "خصوصية بدون إنترنت" else "Offline Privacy",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        LtrTechnicalBanner(
                            text = state.activeModelFile.ifBlank {
                                if (ar) "لا يوجد نموذج GGUF محدد" else "No GGUF model selected"
                            }
                        )
                    }
                    if (isLocal) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = {
                    onDismiss()
                    onOpenModelsTab()
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (ar) "إدارة النماذج ومفاتيح API" else "Manage Models & API Keys")
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
