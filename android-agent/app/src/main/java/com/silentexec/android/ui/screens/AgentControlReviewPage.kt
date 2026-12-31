package com.silentexec.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.theme.DesignTokens

/**
 * A display-only proposal. This object is not consent, a model result, a
 * target identity stamp, or an executable command. The isolated UI fixture
 * is its only current issuer; there is deliberately no approval callback.
 */
internal class AgentControlReviewPreview private constructor(
    val arabic: Boolean,
    val status: Status
) {
    enum class Status { PENDING, REJECTED, CANCELLED }
    enum class Decision { REJECT, CANCEL, BACK }

    internal fun terminal(decision: Decision): AgentControlReviewPreview? =
        if (status != Status.PENDING) null
        else AgentControlReviewPreview(arabic, if (decision == Decision.REJECT) Status.REJECTED else Status.CANCELLED)

    internal val appLabel get() = if (arabic) "تطبيق تجريبي" else "Sample application"
    internal val packageName get() = "example.silentexec.preview"
    internal val componentName get() = "example.silentexec.preview.SettingsActivity"
    internal val goal get() = if (arabic) "فعّل وضع التركيز في التطبيق التجريبي." else "Enable focus mode in the sample application."
    internal val control get() = if (arabic) "وضع التركيز" else "Focus mode"

    companion object {
        internal fun fixture(arabic: Boolean) = AgentControlReviewPreview(arabic, Status.PENDING)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AgentControlReviewPage(
    preview: AgentControlReviewPreview,
    onDecision: (AgentControlReviewPreview, AgentControlReviewPreview.Decision) -> Unit,
    modifier: Modifier = Modifier
) {
    val ar = preview.arabic
    fun tr(en: String, arabic: String) = if (ar) arabic else en
    val pending = preview.status == AgentControlReviewPreview.Status.PENDING
    val cancel = tr("Cancel review", "إلغاء المراجعة")
    val reject = tr("Reject", "رفض")
    val approve = tr("Approve and reopen", "الموافقة وإعادة الفتح")
    val back = tr("Back to Agent", "العودة إلى الوكيل")
    val noAction = tr("No action has run.", "لم يُنفّذ أي إجراء.")
    val unavailable = tr("Verified continuation unavailable.", "المتابعة الموثّقة غير متاحة.")
    val decisionCancel = {
        onDecision(preview, if (pending) AgentControlReviewPreview.Decision.CANCEL else AgentControlReviewPreview.Decision.BACK)
    }
    BackHandler { decisionCancel() }

    CompositionLocalProvider(LocalLayoutDirection provides if (ar) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        Column(
            modifier.fillMaxSize().testTag("agent_review_page").semantics { testTagsAsResourceId = true }
        ) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.ScreenHorizontalPadding,
                    vertical = DesignTokens.SpacingXs)) {
                    Text(tr("Preview only", "معاينة فقط"), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("agent_review_preview_only"))
                    Text(tr("Review proposed action", "مراجعة الإجراء المقترح"),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("agent_review_title").semantics { heading() })
                    if (pending) TextButton(
                        onClick = decisionCancel,
                        modifier = Modifier.align(Alignment.End).heightIn(min = DesignTokens.MinimumTouchTarget)
                            .testTag("agent_review_cancel").semantics { contentDescription = cancel; role = Role.Button }
                    ) { Text(cancel) }
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("agent_review_scroll"),
                contentPadding = PaddingValues(horizontal = DesignTokens.ScreenHorizontalPadding,
                    vertical = DesignTokens.SpacingSm),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)
            ) {
                if (pending) {
                    item(key = "goal") {
                        ReviewSection(tr("Your goal", "هدفك"), "agent_review_goal") {
                            Text(preview.goal, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    item(key = "app") {
                        ReviewSection(tr("Selected application", "التطبيق المختار"), "agent_review_app") {
                            Text(preview.appLabel, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                            // Technical identity is readable in LTR even within an RTL page.
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(preview.packageName, style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.fillMaxWidth().testTag("agent_review_package"))
                                Text(preview.componentName, style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.fillMaxWidth().testTag("agent_review_component"))
                            }
                        }
                    }
                    item(key = "control") {
                        ReviewSection(tr("Proposed control", "العنصر المقترح"), "agent_review_control") {
                            Text(preview.control, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                // Stack on all compact widths and large type; no truncated labels.
                                val sideBySide = maxWidth >= 440.dp
                                if (sideBySide) Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.SpacingSm)) {
                                    ReviewState(tr("Current", "الحالة الحالية"), tr("Off", "متوقف"), false, Modifier.weight(1f))
                                    ReviewState(tr("Proposed", "الحالة المقترحة"), tr("On", "مفعّل"), true, Modifier.weight(1f))
                                } else Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)) {
                                    ReviewState(tr("Current", "الحالة الحالية"), tr("Off", "متوقف"), false, Modifier.fillMaxWidth())
                                    ReviewState(tr("Proposed", "الحالة المقترحة"), tr("On", "مفعّل"), true, Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                } else item(key = "terminal") {
                    ReviewSection(
                        if (preview.status == AgentControlReviewPreview.Status.REJECTED)
                            tr("Review rejected", "رُفضت المراجعة")
                        else tr("Review cancelled", "أُلغيت المراجعة"), "agent_review_terminal"
                    ) {
                        Text(noAction, style = MaterialTheme.typography.bodyLarge)
                        Text(tr("You can return to the Agent workspace.", "يمكنك العودة إلى واجهة الوكيل."),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 1.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.ScreenHorizontalPadding,
                    vertical = DesignTokens.SpacingSm), verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)) {
                    Text(noAction, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.testTag("agent_review_no_action").semantics { liveRegion = LiveRegionMode.Polite })
                    if (pending) {
                        Text(unavailable, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("agent_review_unavailable"))
                        OutlinedButton(
                            onClick = { onDecision(preview, AgentControlReviewPreview.Decision.REJECT) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                                .testTag("agent_review_reject").semantics { contentDescription = reject; role = Role.Button },
                            shape = DesignTokens.PrimaryButtonShape
                        ) { Text(reject) }
                        Button(
                            onClick = {}, enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                                .testTag("agent_review_approve").semantics { contentDescription = approve; role = Role.Button },
                            shape = DesignTokens.PrimaryButtonShape
                        ) { Text(approve) }
                    } else Button(
                        onClick = { onDecision(preview, AgentControlReviewPreview.Decision.BACK) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = DesignTokens.MinimumTouchTarget)
                            .testTag("agent_review_back").semantics { contentDescription = back; role = Role.Button },
                        shape = DesignTokens.PrimaryButtonShape
                    ) { Text(back) }
                }
            }
        }
    }
}

@Composable
private fun ReviewSection(title: String, tag: String, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = DesignTokens.CardShape,
        modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(DesignTokens.SpacingMd), verticalArrangement = Arrangement.spacedBy(DesignTokens.SpacingXs)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() })
            content()
        }
    }
}

@Composable
private fun ReviewState(label: String, value: String, proposed: Boolean, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = if (proposed) scheme.primaryContainer else scheme.surface,
        contentColor = if (proposed) scheme.onPrimaryContainer else scheme.onSurface,
        shape = DesignTokens.InnerControlShape, modifier = modifier) {
        Column(Modifier.padding(DesignTokens.SpacingSm)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag(if (proposed) "agent_review_proposed" else "agent_review_current"))
        }
    }
}
