package com.silentexec.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.R
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.theme.DesignTokens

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
        // Material3 1.3 derives dialog bars from the system theme, which may
        // differ from the app-selected palette. Set only this dialog window.
        val view = LocalView.current
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        val lightStatusBar = MaterialTheme.colorScheme.background.luminance() > 0.5f
        val lightNavigationBar = MaterialTheme.colorScheme.surface.luminance() > 0.5f
        SideEffect {
            if (dialogWindow != null) {
                WindowCompat.getInsetsController(dialogWindow, view).apply {
                    isAppearanceLightStatusBars = lightStatusBar
                    isAppearanceLightNavigationBars = lightNavigationBar
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DesignTokens.ScreenHorizontalPadding)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(DesignTokens.HeaderIconSize)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.perm_hub_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.perm_hub_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.End).heightIn(min = DesignTokens.MinimumTouchTarget),
                shape = DesignTokens.PrimaryButtonShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(stringResource(R.string.perm_hub_dismiss))
            }

            // 1. Accessibility Service
            PermissionListRow(
                icon = Icons.Default.AccessibilityNew,
                title = stringResource(R.string.perm_hub_a11y_title),
                subtitle = stringResource(R.string.perm_hub_a11y_subtitle),
                granted = state.accessibilityEnabled,
                required = true,
                actionLabel = stringResource(if (state.accessibilityEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_enable),
                onAction = onOpenAccessibility
            )

            // 2. Display Over Other Apps
            PermissionListRow(
                icon = Icons.Default.Layers,
                title = stringResource(R.string.perm_hub_overlay_title),
                subtitle = stringResource(R.string.perm_hub_overlay_subtitle),
                granted = state.overlayEnabled,
                required = false,
                actionLabel = stringResource(if (state.overlayEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_enable),
                onAction = onOpenOverlay
            )

            // 3. Battery Optimization Unrestricted + Samsung One UI Tip
            PermissionListRow(
                icon = Icons.Default.BatteryChargingFull,
                title = stringResource(R.string.perm_hub_battery_title),
                subtitle = stringResource(R.string.perm_hub_battery_subtitle),
                granted = state.batteryUnrestricted,
                required = false,
                actionLabel = stringResource(if (state.batteryUnrestricted) R.string.perm_hub_action_granted else R.string.perm_hub_action_unrestrict),
                onAction = onRequestBatteryUnrestricted
            )

            // 4. Notifications
            PermissionListRow(
                icon = Icons.Default.Notifications,
                title = stringResource(R.string.perm_hub_notif_title),
                subtitle = stringResource(R.string.perm_hub_notif_subtitle),
                granted = state.notificationsEnabled,
                required = false,
                actionLabel = stringResource(if (state.notificationsEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_allow),
                onAction = onRequestNotifications
            )

            // 5. Microphone
            PermissionListRow(
                icon = Icons.Default.Mic,
                title = stringResource(R.string.perm_hub_mic_title),
                subtitle = stringResource(R.string.perm_hub_mic_subtitle),
                granted = state.microphoneEnabled,
                required = false,
                actionLabel = stringResource(if (state.microphoneEnabled) R.string.perm_hub_action_granted else R.string.perm_hub_action_allow),
                onAction = onRequestMicrophone
            )

            // 6. Shizuku Smart 3-State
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
            PermissionListRow(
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionListRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    required: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    // Text as well as color describes each permission state.
    val badgeColor = when {
        granted -> MaterialTheme.colorScheme.primary
        required -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val badgeText = when {
        granted -> stringResource(R.string.perm_hub_action_granted)
        required -> stringResource(R.string.perm_hub_badge_required)
        else -> stringResource(R.string.perm_hub_badge_optional)
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else icon,
                contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(DesignTokens.HeaderIconSize)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelMedium,
                color = badgeColor,
                modifier = Modifier.align(Alignment.CenterVertically)
            )
            val actionModifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
            val actionPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
            if (required && !granted) {
                Button(
                    onClick = onAction,
                    modifier = actionModifier,
                    shape = DesignTokens.PrimaryButtonShape,
                    contentPadding = actionPadding
                ) { Text(actionLabel) }
            } else {
                OutlinedButton(
                    onClick = onAction,
                    modifier = actionModifier,
                    shape = DesignTokens.PrimaryButtonShape,
                    contentPadding = actionPadding
                ) { Text(actionLabel) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
