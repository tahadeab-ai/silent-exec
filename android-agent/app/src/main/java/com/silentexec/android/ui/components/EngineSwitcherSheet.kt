package com.silentexec.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.theme.DesignTokens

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
    val cloudSetupMissing = !state.storedCloudVerified && (!isCloud || state.storedCloudModel.isBlank())

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DesignTokens.ScreenHorizontalPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (ar) "تبديل محرك الذكاء الاصطناعي" else "Switch AI Engine",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = if (ar) {
                    "اختر أين تتم معالجة طلبك على الجهاز أو لدى مزوّد سحابي."
                } else {
                    "Choose where requests are processed: on this device or by a cloud provider."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            TextButton(
                onClick = {
                    onDismiss()
                    onOpenModelsTab()
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (ar) "إدارة النماذج ومفاتيح API" else "Manage Models & API Keys")
            }

            // Cloud selection does not prove that the provider can be reached.
            Surface(
                onClick = {
                    onSelectCloud()
                    onDismiss()
                },
                shape = RoundedCornerShape(12.dp),
                color = if (isCloud) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                border = if (isCloud) BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.primary)
                    else null,
                modifier = Modifier
                    .testTag("engine_cloud_provider")
                    .fillMaxWidth()
                    .heightIn(min = DesignTokens.MinimumTouchTarget)
                    .semantics { selected = isCloud }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (ar) "المزوّد السحابي" else "Cloud provider",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = when {
                                cloudSetupMissing -> if (ar) "لم يكتمل إعداد المزوّد" else "Cloud setup incomplete"
                                state.storedCloudVerified -> if (ar) "إعداد مختبر سابقًا" else "Previously tested configuration"
                                else -> if (ar) "المزوّد الحالي غير متحقق منه" else "Current provider not verified"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (state.storedCloudModel.isNotBlank()) {
                            Text(
                                text = state.storedCloudModel,
                                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = if (ar) "تُرسل بيانات الطلب اللازمة إلى المزوّد الذي تختاره."
                                else "Request data is sent to the provider you choose.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isCloud) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Local selection does not prove that the selected model can load.
            Surface(
                onClick = {
                    onSelectLocal()
                    onDismiss()
                },
                shape = RoundedCornerShape(12.dp),
                color = if (isLocal) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f)
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                border = if (isLocal) BorderStroke(DesignTokens.HairlineBorder, MaterialTheme.colorScheme.primary)
                    else null,
                modifier = Modifier
                    .testTag("engine_local_provider")
                    .fillMaxWidth()
                    .heightIn(min = DesignTokens.MinimumTouchTarget)
                    .semantics { selected = isLocal }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (ar) "نموذج على الجهاز" else "On-device model",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (state.activeModelFile.isBlank()) {
                            Text(
                                text = if (ar) "لم تختر نموذجًا محليًا" else "No local model selected",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = state.activeModelFile,
                                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = if (ar) "يعمل دون إنترنت بعد تثبيت نموذج متوافق."
                                else "Works offline after a compatible model is installed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isLocal) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}
