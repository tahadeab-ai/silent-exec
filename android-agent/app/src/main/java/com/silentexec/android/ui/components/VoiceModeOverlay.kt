package com.silentexec.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.silentexec.android.voice.LocalAsrEngine
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceActionKind
import com.silentexec.android.voice.VoiceActionTicket
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceModeOverlay(
    voiceController: VoiceController,
    isArabic: Boolean,
    allowSettingsSheet: Boolean = true,
    onClose: () -> Unit
) {
    val state = voiceController.state
    var showVoiceSettings by remember { mutableStateOf(false) }
    val canListen = state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE
    val requestedArabic = state.requestedArabic ?: isArabic
    val showSetup = state.recognitionAvailability == LocalRecognitionAvailability.PROVIDER_UNAVAILABLE || state.languageUnavailable
    val canStart = state.phase == VoicePhase.IDLE && canListen && !state.languageUnavailable
    val statusText = when (state.phase) {
        VoicePhase.STARTING -> if (isArabic) "جارٍ تشغيل الميكروفون المحلي…" else "Starting local microphone…"
        VoicePhase.LISTENING -> if (isArabic) "أستمع إليك..." else "Listening..."
        VoicePhase.FINALIZING -> if (isArabic) "جارٍ انتظار النص النهائي…" else "Waiting for final transcript…"
        VoicePhase.PAUSED_GENERATING -> if (isArabic) "متوقف مؤقتاً أثناء التوليد..." else "Paused while generating..."
        VoicePhase.SPEAKING -> if (isArabic) "يتحدث..." else "Speaking..."
        VoicePhase.IDLE -> if (!canListen || state.languageUnavailable) {
            if (isArabic) "الإملاء المحلي غير متاح" else "Offline dictation unavailable"
        } else if (isArabic) "اضغط على الميكروفون للتحدث" else "Tap the microphone to speak"
    }
    val renderedAction = voiceController.renderedAction()
    val actionEnabled = canStart || renderedAction.kind == VoiceActionKind.FINISH ||
        renderedAction.kind == VoiceActionKind.CANCEL || renderedAction.kind == VoiceActionKind.STOP_PLAYBACK
    val onVoiceAction: (VoiceActionTicket) -> Unit = { ticket ->
        voiceController.performRenderedAction(ticket, isArabic)
    }

    // Solid, theme-aware surface rather than a painted translucent full-screen orb.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            key(renderedAction.kind, renderedAction.generation, renderedAction.captureToken) {
                IconButton(
                    onClick = {
                        if (allowSettingsSheet && renderedAction.kind == VoiceActionKind.START &&
                            voiceController.isRenderedActionCurrent(renderedAction)) showVoiceSettings = true
                    },
                    enabled = allowSettingsSheet && state.phase == VoicePhase.IDLE,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Default.Tune,
                        contentDescription = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Text(
                text = if (isArabic) "وضع الصوت التفاعلي" else "Voice Mode",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
            )
            key(renderedAction.kind, renderedAction.generation, renderedAction.captureToken) {
                IconButton(
                    onClick = { voiceController.closeRenderedOverlay(renderedAction, onClose) },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = if (isArabic) "إغلاق" else "Close",
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        // The status/transcript can scroll independently; controls do not disappear at large font size.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(80.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    VoicePrimaryActionButton(
                        ticket = renderedAction,
                        enabled = actionEnabled,
                        isArabic = isArabic,
                        compact = true,
                        modifier = Modifier.size(56.dp),
                        onAction = onVoiceAction
                    )
                }
            }
            Text(
                text = statusText,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )

            if (state.phase == VoicePhase.IDLE) {
                Text(
                    text = if (isArabic) "لغة الإملاء" else "Dictation language",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                key(renderedAction.kind, renderedAction.generation, renderedAction.captureToken) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(true to "العربية", false to "English").forEach { (arabic, label) ->
                            val selected = requestedArabic == arabic
                            Row(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = {
                                        if (!selected && voiceController.isRenderedActionCurrent(renderedAction))
                                            voiceController.selectRecognitionLanguage(arabic, isArabic)
                                    }
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            if (state.liveTranscript.isNotBlank() &&
                (state.phase == VoicePhase.STARTING || state.phase == VoicePhase.LISTENING ||
                    state.phase == VoicePhase.FINALIZING)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (isArabic) "نص مؤقت (بانتظار النتيجة النهائية)" else "Partial transcript (not final)", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(state.liveTranscript, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            if (!state.errorMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
            if (showSetup && state.phase == VoicePhase.IDLE) {
                key(renderedAction.kind, renderedAction.generation, renderedAction.captureToken) {
                    OutlinedButton(
                        onClick = {
                            if (voiceController.isRenderedActionCurrent(renderedAction))
                                voiceController.openVoiceInputSettings(isArabic)
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Text(if (isArabic) "فتح إعدادات الإدخال الصوتي" else "Open voice input settings")
                    }
                    TextButton(
                        onClick = {
                            if (voiceController.isRenderedActionCurrent(renderedAction))
                                voiceController.refreshRecognitionAvailability(isArabic)
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        Text(if (isArabic) "إعادة التحقق" else "Recheck offline recognizer")
                    }
                }
            }
        }

        // Keep a clearly labelled primary action within reach even when content is scrolled.
        VoicePrimaryActionButton(
            ticket = renderedAction,
            enabled = actionEnabled,
            isArabic = isArabic,
            compact = false,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            onAction = onVoiceAction
        )
    }

    if (showVoiceSettings && allowSettingsSheet) {
        val voices = remember(showVoiceSettings) { voiceController.availableVoices() }
        ModalBottomSheet(
            onDismissRequest = { showVoiceSettings = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(if (isArabic) "محرك تحويل الصوت إلى نص" else "Speech recognition engine",
                    style = MaterialTheme.typography.labelMedium)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(when (state.recognitionEngine) {
                            LocalAsrEngine.SYSTEM_ON_DEVICE -> if (isArabic) "محرك Android المحلي" else "Android on-device recognizer"
                        }, style = MaterialTheme.typography.titleSmall)
                        Text(if (canListen) {
                            if (isArabic) "المحرك متاح؛ توفر اللغة يعتمد على حزمة النظام." else
                                "Recognizer available; language availability depends on its system pack."
                        } else if (isArabic) "المحرك غير متاح أو لم يتم التحقق منه." else
                            "Recognizer unavailable or not checked.", style = MaterialTheme.typography.bodySmall)
                        Text(if (isArabic) "يختار النظام النموذج الداخلي. لا تتوفر نماذج صوتية أخرى في التطبيق حاليًا." else
                            "Android manages the underlying model. No other speech recognition model is integrated yet.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "قراءة الردود أثناء فتح وضع الصوت" else "Read replies while Voice Mode is open",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = state.autoSpeakEnabled,
                        onCheckedChange = { state.autoSpeakEnabled = it }
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        if (isArabic) "سرعة النطق: ${String.format("%.2fx", state.speechRate)}"
                        else "Speech Rate: ${String.format("%.2fx", state.speechRate)}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Slider(
                        value = state.speechRate,
                        onValueChange = { state.speechRate = it },
                        valueRange = 0.75f..1.75f,
                        steps = 3
                    )
                }

                if (voices.isNotEmpty()) {
                    Text(
                        text = if (isArabic) "صوت قراءة النص (TTS)" else "Text-to-speech voice (TTS)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    voices.take(8).forEach { v ->
                        val selected = state.selectedVoiceName == v.name
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { state.selectedVoiceName = v.name }
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(
                                text = "${v.locale.displayLanguage} (${v.name.takeLast(16)})",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/**
 * Bind the actual click node to an action generation, not merely its callback.
 * A press begun on Finish is cancelled if the node changes to Cancel before
 * pointer-up. RMS and partial text updates do not change the generation.
 */
@Composable
internal fun VoicePrimaryActionButton(
    ticket: VoiceActionTicket,
    enabled: Boolean,
    isArabic: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onAction: (VoiceActionTicket) -> Unit
) {
    val active = ticket.kind == VoiceActionKind.FINISH || ticket.kind == VoiceActionKind.CANCEL ||
        ticket.kind == VoiceActionKind.STOP_PLAYBACK
    val label = when (ticket.kind) {
        VoiceActionKind.CANCEL -> if (isArabic) "إلغاء الإملاء" else "Cancel dictation"
        VoiceActionKind.FINISH -> if (isArabic) "أنهِ التسجيل" else "Finish recording"
        VoiceActionKind.STOP_PLAYBACK -> if (isArabic) "أوقف القراءة الصوتية" else "Stop reading aloud"
        else -> if (isArabic) "ابدأ التحدث" else "Start speaking"
    }
    key(ticket.kind, ticket.generation, ticket.captureToken) {
        if (compact) {
            FilledIconButton(
                onClick = { onAction(ticket) },
                enabled = enabled,
                modifier = modifier,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (active) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (active) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                Icon(
                    imageVector = if (active) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = label,
                    modifier = Modifier.size(24.dp)
                )
            }
        } else {
            Button(
                onClick = { onAction(ticket) },
                enabled = enabled,
                colors = if (active) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ) else ButtonDefaults.buttonColors(),
                modifier = modifier,
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    if (active) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Text(label, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}
