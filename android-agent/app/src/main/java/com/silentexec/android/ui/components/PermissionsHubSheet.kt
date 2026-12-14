package com.silentexec.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.R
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
                        text = stringResource(R.string.perm_hub_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.perm_hub_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.perm_hub_dismiss), fontWeight = FontWeight.SemiBold)
            }

            // 1. Accessibility Service
            PermissionRowCard(
                icon = Icons.Default.AccessibilityNew,
                title = stringResource(R.string.perm_hub_a11y_title),
                subtitle = stringResource(R.string.perm_hub_a11y_subtitle),
                granted = state.accessibilityEnabled,
                required = true,
                actionLabel = stringResource(if (state.accessibilityEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_enable),
                onAction = onOpenAccessibility
            )

            // 2. Display Over Other Apps
            PermissionRowCard(
                icon = Icons.Default.Layers,
                title = stringResource(R.string.perm_hub_overlay_title),
                subtitle = stringResource(R.string.perm_hub_overlay_subtitle),
                granted = state.overlayEnabled,
                required = false,
                actionLabel = stringResource(if (state.overlayEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_enable),
                onAction = onOpenOverlay
            )

            // 3. Battery Optimization Unrestricted + Samsung One UI Tip
            PermissionRowCard(
                icon = Icons.Default.BatteryChargingFull,
                title = stringResource(R.string.perm_hub_battery_title),
                subtitle = stringResource(R.string.perm_hub_battery_subtitle),
                granted = state.batteryUnrestricted,
                required = false,
                actionLabel = stringResource(if (state.batteryUnrestricted) R.string.perm_hub_action_granted else R.string.perm_hub_action_unrestrict),
                onAction = onRequestBatteryUnrestricted
            )

            // 4. Notifications
            PermissionRowCard(
                icon = Icons.Default.Notifications,
                title = stringResource(R.string.perm_hub_notif_title),
                subtitle = stringResource(R.string.perm_hub_notif_subtitle),
                granted = state.notificationsEnabled,
                required = false,
                actionLabel = stringResource(if (state.notificationsEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_allow),
                onAction = onRequestNotifications
            )

            // 5. Microphone
            PermissionRowCard(
                icon = Icons.Default.Mic,
                title = stringResource(R.string.perm_hub_mic_title),
                subtitle = stringResource(R.string.perm_hub_mic_subtitle),
                granted = state.microphoneEnabled,
                required = false,
                actionLabel = stringResource(if (state.microphoneEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_allow),
                onAction = onRequestMicrophone
            )

            // 6. Shizuku Smart 3-State Card
            val shizukuActionText = when {
                state.shizukuAuthorized -> stringResource(R.string.perm_hub_shizuku_connected)
                !state.shizukuInstalled -> stringResource(R.string.perm_hub_shizuku_install)
                !state.shizukuRunning -> stringResource(R.string.perm_hub_shizuku_open)
                else -> stringResource(R.string.perm_hub_shizuku_authorize)
            }
            val shizukuSubtitle = when {
                state.shizukuAuthorized -> stringResource(R.string.perm_hub_shizuku_sub_connected)
                !state.shizukuInstalled -> stringResource(R.string.perm_hub_shizuku_sub_install)
                !state.shizukuRunning -> stringResource(R.string.perm_hub_shizuku_sub_open)
                else -> stringResource(R.string.perm_hub_shizuku_sub_authorize)
            }
            PermissionRowCard(
                icon = Icons.Default.Terminal,
                title = stringResource(R.string.perm_hub_shizuku_title),
                subtitle = shizukuSubtitle,
                granted = state.shizukuAuthorized,
                required = false,
                actionLabel = shizukuActionText,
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
    onAction: () -> Unit
) {
    val badgeColor = when {
        granted -> SilentExecColors.Success
        required -> SilentExecColors.Error
        else -> SilentExecColors.Warning
    }
    val badgeText = when {
        granted -> stringResource(R.string.perm_hub_action_granted)
        required -> stringResource(R.string.perm_hub_badge_required)
        else -> stringResource(R.string.perm_hub_badge_optional)
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
        border = BorderStroke(1.dp, if (granted) SilentExecColors.Success.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (granted) Icons.Default.CheckCircle else icon,
                    contentDescription = null,
                    tint = if (granted) SilentExecColors.Success else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = badgeColor.copy(alpha = 0.12f)
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val actionModifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)
            val actionPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
            if (required && !granted) {
                Button(onClick = onAction, modifier = actionModifier, contentPadding = actionPadding) {
                    Text(actionLabel)
                }
            } else {
                OutlinedButton(onClick = onAction, modifier = actionModifier, contentPadding = actionPadding) {
                    Text(actionLabel)
                }
            }
        }
    }
}
