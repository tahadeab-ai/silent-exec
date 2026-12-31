package com.silentexec.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Calculate
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.silentexec.android.core.SkillManifest
import com.silentexec.android.ui.theme.DesignTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsManagerSheet(
    isArabic: Boolean,
    skills: List<SkillManifest>,
    onToggleSkill: (String, Boolean) -> Unit,
    onCreateCustomSkill: (name: String, description: String, instructions: String) -> Unit,
    onDeleteCustomSkill: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    // A management sheet contains real scrollable actions, not a preview. Avoid
    // an initial half-height anchor clipping the list below the display.
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val stackSkillActions = LocalDensity.current.fontScale >= 1.5f

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        // Header and list share the same scroll container so neither disappears at large font sizes.
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
            contentPadding = PaddingValues(
                start = DesignTokens.ScreenHorizontalPadding,
                top = 8.dp,
                end = DesignTokens.ScreenHorizontalPadding,
                bottom = 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isArabic) "المهارات المثبتة (${skills.count { it.enabled }}/${skills.size})"
                        else "Installed Skills (${skills.count { it.enabled }}/${skills.size})",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (isArabic) "مهارات ذكية مثبتة تلقائياً وجاهزة للاستدعاء"
                        else "Auto-installed model-callable capabilities",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { showCreateDialog = true },
                        modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
                        shape = DesignTokens.PrimaryButtonShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(DesignTokens.HeaderIconSize))
                        Spacer(Modifier.size(4.dp))
                        Text(if (isArabic) "إضافة" else "Create")
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            items(skills, key = { it.id }) { skill ->
                val name = if (isArabic && skill.nameAr.isNotBlank()) skill.nameAr else skill.name
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (skill.isBuiltIn) {
                            Icon(
                                imageVector = builtInSkillIcon(skill.id),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(DesignTokens.HeaderIconSize)
                            )
                        } else {
                            Text(
                                skill.icon,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.widthIn(max = 48.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (!stackSkillActions) {
                            SkillToggle(skill, name, isArabic, onToggleSkill)
                        }
                    }
                    // With large system fonts, reserve the full line for the name
                    // and put controls above long metadata/descriptions.
                    if (stackSkillActions) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SkillToggle(skill, name, isArabic, onToggleSkill)
                            if (!skill.isBuiltIn) {
                                DeleteSkillButton(skill, name, isArabic, onDeleteCustomSkill)
                            }
                        }
                    }
                    Text(
                        text = skill.toolName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (isArabic && skill.descriptionAr.isNotBlank()) skill.descriptionAr else skill.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!stackSkillActions && !skill.isBuiltIn) {
                        DeleteSkillButton(
                            skill, name, isArabic, onDeleteCustomSkill,
                            modifier = Modifier.align(Alignment.End)
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }

    if (showCreateDialog) {
        var name by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        var instructions by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = {
                Text(if (isArabic) "إنشاء مهارة مخصصة" else "Create Custom Skill")
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        colors = DesignTokens.outlinedFormFieldColors(),
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(if (isArabic) "اسم المهارة" else "Skill Name") },
                        singleLine = true,
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        colors = DesignTokens.outlinedFormFieldColors(),
                        value = desc,
                        onValueChange = { desc = it },
                        label = { Text(if (isArabic) "الوصف" else "Description") },
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        colors = DesignTokens.outlinedFormFieldColors(),
                        value = instructions,
                        onValueChange = { instructions = it },
                        label = { Text(if (isArabic) "التعليمات للنموذج" else "Instructions") },
                        minLines = 2,
                        shape = DesignTokens.PrimaryButtonShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (name.isNotBlank()) {
                            onCreateCustomSkill(name, desc, instructions)
                            showCreateDialog = false
                        }
                    },
                    enabled = name.isNotBlank(),
                    shape = DesignTokens.PrimaryButtonShape,
                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(if (isArabic) "حفظ" else "Save")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showCreateDialog = false },
                    modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget)
                ) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
            }
        )
    }
}

@Composable
private fun SkillToggle(
    skill: SkillManifest,
    name: String,
    isArabic: Boolean,
    onToggleSkill: (String, Boolean) -> Unit
) {
    Switch(
        checked = skill.enabled,
        onCheckedChange = { onToggleSkill(skill.id, it) },
        modifier = Modifier.heightIn(min = DesignTokens.MinimumTouchTarget).semantics {
            contentDescription = if (isArabic) "تفعيل $name" else "Enable $name"
        }
    )
}

@Composable
private fun DeleteSkillButton(
    skill: SkillManifest,
    name: String,
    isArabic: Boolean,
    onDeleteCustomSkill: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    IconButton(
        onClick = { onDeleteCustomSkill(skill.id) },
        modifier = modifier.size(DesignTokens.MinimumTouchTarget)
    ) {
        Icon(
            Icons.Default.DeleteOutline,
            contentDescription = if (isArabic) "حذف $name" else "Delete $name",
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(DesignTokens.HeaderIconSize)
        )
    }
}

/** Consistent vector icon weights for built-in tools; custom manifest icons are preserved. */
private fun builtInSkillIcon(id: String): ImageVector = when (id) {
    "ui_navigator" -> Icons.Default.AccessibilityNew
    "web_search" -> Icons.Default.Search
    "doc_analyst" -> Icons.Default.Description
    "vision_ocr" -> Icons.Default.Image
    "device_control" -> Icons.Default.Settings
    "math_evaluator" -> Icons.Default.Calculate
    "memory_notes" -> Icons.Default.Psychology
    "task_planner" -> Icons.Default.Checklist
    else -> Icons.Rounded.Extension
}
