package com.silentexec.android.ui.components

import android.speech.tts.Voice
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
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import com.silentexec.android.voice.VoicePrimaryPresentation
import com.silentexec.android.voice.VoiceUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceModeOverlay(
    voiceController: VoiceController,
    isArabic: Boolean,
    allowSettingsSheet: Boolean = true,
    onClose: () -> Unit
) {
    val rendered = voiceController.primaryRender
    VoiceModeOverlayContent(
        state = voiceController.state,
        isArabic = isArabic,
        allowSettingsSheet = allowSettingsSheet,
        primary = rendered.presentation,
        primaryKey = rendered.receipt ?: rendered.presentation,
        onPrimary = { voiceController.dispatchPrimary(rendered.receipt) },
        onClose = {
            voiceController.cancelListening()
            voiceController.stopSpeaking()
            onClose()
        },
        onSelectLanguage = { voiceController.selectRecognitionLanguage(it, isArabic) },
        onOpenInputSettings = { voiceController.openVoiceInputSettings(isArabic) },
        onRefreshInput = { voiceController.refreshRecognitionAvailability(isArabic) },
        availableVoices = voiceController::availableVoices,
    )
}

/** Rendering takes only presentation state and callbacks, never a VoiceController or a receipt constructor. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceModeOverlayContent(
    state: VoiceUiState,
    isArabic: Boolean,
    allowSettingsSheet: Boolean,
    primary: VoicePrimaryPresentation,
    primaryKey: Any,
    onPrimary: () -> Unit,
    onClose: () -> Unit,
    onSelectLanguage: (Boolean) -> Unit,
    onOpenInputSettings: () -> Unit,
    onRefreshInput: () -> Unit,
    availableVoices: () -> List<Voice>,
) {
    var showVoiceSettings by remember { mutableStateOf(false) }
    val canListen = state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE
    val requestedArabic = state.requestedArabic ?: isArabic
    val showSetup = state.recognitionAvailability == LocalRecognitionAvailability.PROVIDER_UNAVAILABLE || state.languageUnavailable
    val isActive = primary == VoicePrimaryPresentation.FINISH_CAPTURE || primary == VoicePrimaryPresentation.STOP_PLAYBACK
    val canStart = primary == VoicePrimaryPresentation.START
    val statusText = if (primary == VoicePrimaryPresentation.FINISHING) {
        if (isArabic) "جارٍ إنهاء التسجيل..." else "Finishing recording..."
    } else if (primary == VoicePrimaryPresentation.PLAYBACK_HELD) {
        if (isArabic) "لم يُؤكد توقف القراءة الصوتية" else "Local playback stop not confirmed"
    } else when (state.phase) {
        VoicePhase.LISTENING -> if (isArabic) "أستمع إليك..." else "Listening..."
        VoicePhase.PAUSED_GENERATING -> if (isArabic) "متوقف مؤقتاً أثناء التوليد..." else "Paused while generating..."
        VoicePhase.SPEAKING -> if (isArabic) "يتحدث..." else "Speaking..."
        VoicePhase.IDLE -> if (!canListen) {
            if (isArabic) "الإملاء المحلي غير متاح" else "Offline dictation unavailable"
        } else if (isArabic) "اضغط على الميكروفون للتحدث" else "Tap the microphone to speak"
    }
    val actionLabel = when (primary) {
        VoicePrimaryPresentation.FINISH_CAPTURE -> if (isArabic) "أنهِ التسجيل" else "Finish recording"
        VoicePrimaryPresentation.STOP_PLAYBACK -> if (isArabic) "أوقف القراءة الصوتية" else "Stop reading aloud"
        VoicePrimaryPresentation.FINISHING -> if (isArabic) "جارٍ إنهاء التسجيل" else "Finishing recording"
        VoicePrimaryPresentation.PLAYBACK_HELD -> if (isArabic) "إيقاف غير مؤكد" else "Stop unconfirmed"
        else -> if (isArabic) "ابدأ التحدث" else "Start speaking"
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
            IconButton(
                onClick = { showVoiceSettings = true },
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                    modifier = Modifier.size(22.dp)
                )
            }
            Text(
                text = if (isArabic) "وضع الصوت التفاعلي" else "Voice Mode",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
            )
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = if (isArabic) "إغلاق" else "Close",
                    modifier = Modifier.size(22.dp)
                )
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
                    key(primaryKey) {
                        FilledIconButton(
                            onClick = onPrimary,
                            enabled = canStart || isActive,
                            modifier = Modifier.size(56.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isActive) MaterialTheme.colorScheme.errorContainer
                                else MaterialTheme.colorScheme.primaryContainer,
                                contentColor = if (isActive) MaterialTheme.colorScheme.onErrorContainer
                                else MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        ) {
                            Icon(
                                imageVector = if (isActive) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription = actionLabel,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(true to "العربية", false to "English").forEach { (arabic, label) ->
                        val selected = requestedArabic == arabic
                        Row(
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { if (!selected) onSelectLanguage(arabic) }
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

            if (state.liveTranscript.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (isArabic) "النص الملتقط" else "Transcript", style = MaterialTheme.typography.labelMedium,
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
                OutlinedButton(
                    onClick = onOpenInputSettings,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (isArabic) "فتح إعدادات الإدخال الصوتي" else "Open voice input settings")
                }
                TextButton(
                    onClick = onRefreshInput,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (isArabic) "إعادة التحقق" else "Recheck offline recognizer")
                }
            }
        }

        // Keep a clearly labelled primary action within reach even when content is scrolled.
        key(primaryKey) {
            Button(
                onClick = onPrimary,
                enabled = canStart || isActive,
                colors = if (isActive) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ) else ButtonDefaults.buttonColors(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    if (isActive) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    if (isActive) { if (isArabic) "إيقاف" else "Stop" }
                    else if (primary == VoicePrimaryPresentation.FINISHING) { if (isArabic) "جارٍ الإنهاء" else "Finishing" }
                    else if (primary == VoicePrimaryPresentation.PLAYBACK_HELD) { if (isArabic) "إيقاف غير مؤكد" else "Stop unconfirmed" }
                    else { if (isArabic) "تحدث" else "Speak" },
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }

    if (showVoiceSettings && allowSettingsSheet) {
        val voices = remember(showVoiceSettings) { availableVoices() }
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
                        text = if (isArabic) "اختيار الصوت" else "Voice Picker",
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
