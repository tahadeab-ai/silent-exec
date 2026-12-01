package com.silentexec.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.theme.SilentExecColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsHubSheet(
    state: AgentUiState,
    onDismiss: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestMicrophone: () -> Unit,
    onShizukuAction: () -> Unit
) {
    val ar = state.isArabic
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (ar) "مركز الصلاحيات والجاهزية" else "Permissions & System Readiness",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (ar) {
                            "فعّل الصلاحيات الأساسية لضمان عمل الوكيل بسلاسة دون إغلاق من النظام"
                        } else {
                            "Grant required permissions so the agent runs reliably without OS throttling"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            // 1. Accessibility Service
            PermissionRowCard(
                icon = Icons.Default.AccessibilityNew,
                title = if (ar) "خدمة إمكانية الوصول (A11y)" else "Accessibility Service (A11y)",
                subtitle = if (ar) {
                    "مطلوبة لقراءة الشاشة والنقر التلقائي. لأندرويد 13-15: معلومات التطبيق ⋮ ← السماح بالإعدادات المقيدة"
                } else {
                    "Required for screen reading & taps. Android 13–15 sideloads: App Info ⋮ → Allow restricted settings"
                },
                granted = state.accessibilityEnabled,
                required = true,
                actionLabel = if (state.accessibilityEnabled) (if (ar) "مفعّلة" else "Granted ✓") else (if (ar) "تفعيل" else "Enable"),
                isArabic = ar,
                onAction = onOpenAccessibility
            )

            // 2. Display Over Other Apps
            PermissionRowCard(
                icon = Icons.Default.Layers,
                title = if (ar) "الظهور فوق التطبيقات (Overlay)" else "Display Over Other Apps (Overlay)",
                subtitle = if (ar) {
                    "لعرض كبسولة الحالة العائمة وزر الإيقاف الفوري أثناء المهام"
                } else {
                    "Shows the floating Dynamic-Island status pill and instant Stop button"
                },
                granted = state.overlayEnabled,
                required = true,
                actionLabel = if (state.overlayEnabled) (if (ar) "مفعّل" else "Granted ✓") else (if (ar) "تفعيل" else "Enable"),
                isArabic = ar,
                onAction = onOpenOverlay
            )

            // 3. Battery Optimization Unrestricted + Samsung One UI Tip
            PermissionRowCard(
                icon = Icons.Default.BatteryChargingFull,
                title = if (ar) "إلغاء قيود البطارية" else "Battery Optimization Unrestricted",
                subtitle = if (ar) {
                    "نصيحة Samsung One UI: العناية بالجهاز ← البطارية ← تطبيقات لا تنام أبداً ← أضف SilentExec"
                } else {
                    "Samsung One UI Tip: Device Care → Battery → Never sleeping apps → add SilentExec"
                },
                granted = state.batteryUnrestricted,
                required = true,
                actionLabel = if (state.batteryUnrestricted) (if (ar) "غير مقيد" else "Granted ✓") else (if (ar) "استثناء" else "Unrestrict"),
                isArabic = ar,
                onAction = onRequestBatteryUnrestricted
            )

            // 4. Notifications
            PermissionRowCard(
                icon = Icons.Default.Notifications,
                title = if (ar) "الإشعارات (POST_NOTIFICATIONS)" else "Notifications (POST_NOTIFICATIONS)",
                subtitle = if (ar) {
                    "تُبقي إشعار الخدمة الأمامية مرئياً حتى لا يوقف النظام الوكيل في الخلفية"
                } else {
                    "Keeps the Foreground Service notification visible so Android won't demote the agent"
                },
                granted = state.notificationsEnabled,
                required = false,
                actionLabel = if (state.notificationsEnabled) (if (ar) "مفعّلة" else "Granted ✓") else (if (ar) "السماح" else "Allow"),
                isArabic = ar,
                onAction = onRequestNotifications
            )

            // 5. Microphone
            PermissionRowCard(
                icon = Icons.Default.Mic,
                title = if (ar) "الميكروفون (RECORD_AUDIO)" else "Microphone (RECORD_AUDIO)",
                subtitle = if (ar) {
                    "مطلوب للأوامر الصوتية بالعربية والإنجليزية"
                } else {
                    "Required for Arabic and English voice commands"
                },
                granted = state.microphoneEnabled,
                required = false,
                actionLabel = if (state.microphoneEnabled) (if (ar) "مفعّل" else "Granted ✓") else (if (ar) "السماح" else "Allow"),
                isArabic = ar,
                onAction = onRequestMicrophone
            )

            // 6. Shizuku Smart 3-State Card
            val shizukuActionText = when {
                state.shizukuAuthorized -> if (ar) "متصل ✓" else "Shizuku Connected ✓"
                !state.shizukuInstalled -> if (ar) "تثبيت Shizuku" else "Install Shizuku"
                !state.shizukuRunning -> if (ar) "فتح Shizuku" else "Open Shizuku"
                else -> if (ar) "تصريح" else "Authorize"
            }
            val shizukuSubtitle = when {
                state.shizukuAuthorized -> if (ar) "صلاحية Shizuku نشطة كمساعد احتياطي للأوامر" else "Enhanced shell/input fallback is active"
                !state.shizukuInstalled -> if (ar) "غير مثبت — اضغط لتحميل تطبيق Shizuku الرسمي" else "Not installed — tap to download official Shizuku APK"
                !state.shizukuRunning -> if (ar) "مثبّت لكنه لا يعمل — افتحه وشغّله عبر تصحيح الأخطاء اللاسلكي ثم عد هنا" else "Installed but not running — start via Wireless Debugging, then return here"
                else -> if (ar) "Shizuku يعمل — اضغط لمنح الإذن لـ SilentExec" else "Shizuku is running — tap to authorize SilentExec"
            }
            PermissionRowCard(
                icon = Icons.Default.Terminal,
                title = if (ar) "Shizuku (مساعد الأوامر المتقدم)" else "Shizuku (Enhanced Shell/Input Fallback)",
                subtitle = shizukuSubtitle,
                granted = state.shizukuAuthorized,
                required = false,
                actionLabel = shizukuActionText,
                isArabic = ar,
                onAction = onShizukuAction
            )
        }
    }
}

@Composable
private fun PermissionRowCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    required: Boolean,
    actionLabel: String,
    isArabic: Boolean,
    onAction: () -> Unit
) {
    val badgeColor = when {
        granted -> SilentExecColors.Success
        required -> SilentExecColors.Error
        else -> SilentExecColors.Warning
    }
    val badgeText = when {
        granted -> if (isArabic) "مفعّل ✓" else "Granted ✓"
        required -> if (isArabic) "مطلوب" else "Required"
        else -> if (isArabic) "اختياري" else "Optional"
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
        border = BorderStroke(1.dp, if (granted) SilentExecColors.Success.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else icon,
                contentDescription = null,
                tint = if (granted) SilentExecColors.Success else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeColor.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (granted) {
                OutlinedButton(
                    onClick = onAction,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                }
            } else {
                Button(
                    onClick = onAction,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = Color(0xFF041C2C)
                    )
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
