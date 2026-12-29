package com.silentexec.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.theme.DesignTokens

/**
 * A short, calm navigation surface instead of Material's tall default bar.
 * Each tab is one labelled, selectable target; its height can grow when
 * the text scale increases. The system bar remains outside the 56dp target.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CompactNavigationBar(
    activeTab: AgentTab,
    isArabic: Boolean,
    onSelect: (AgentTab) -> Unit
) {
    val destinations = listOf(
        Triple(AgentTab.CHAT, Icons.Default.ChatBubbleOutline, if (isArabic) "محادثة" else "Chat"),
        Triple(AgentTab.AGENT, Icons.Default.AutoAwesome, if (isArabic) "الوكيل" else "Agent"),
        Triple(AgentTab.MODELS, Icons.Default.Hub, if (isArabic) "النماذج" else "Models"),
        Triple(AgentTab.SETTINGS, Icons.Default.Settings, if (isArabic) "الإعدادات" else "Settings")
    )
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().selectableGroup()
                    // Keep automation IDs independent of localized labels without
                    // introducing another spoken accessibility description.
                    .semantics { testTagsAsResourceId = true },
                verticalAlignment = Alignment.CenterVertically
            ) {
                destinations.forEach { (tab, icon, label) ->
                    val selected = activeTab == tab
                    CompactNavigationItem(
                        icon = icon,
                        label = label,
                        selected = selected,
                        onClick = { onSelect(tab) },
                        modifier = Modifier.weight(1f).testTag("silentexec_nav_${tab.name.lowercase()}")
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactNavigationItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
            .heightIn(min = DesignTokens.BottomNavHeight)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = DesignTokens.SpacingXs, vertical = 6.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(DesignTokens.NavigationIconSize))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            color = tint,
            modifier = Modifier.padding(top = 2.dp)
        )
        Spacer(Modifier.padding(top = 2.dp).size(width = 16.dp, height = 2.dp)
            .background(if (selected) tint else Color.Transparent, RoundedCornerShape(1.dp)))
    }
}

@Composable
fun CompactAgentStopBar(isArabic: Boolean, onStop: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
        Row(
            modifier = Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = DesignTokens.SpacingMd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onStop, modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)) {
                Icon(Icons.Default.Stop, contentDescription = null, tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(DesignTokens.IconSize))
                Text(
                    text = if (isArabic) "إيقاف مهمة الوكيل" else "Stop agent task",
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = DesignTokens.SpacingXs)
                )
            }
        }
    }
}
