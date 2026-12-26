package com.silentexec.android.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecColors
import com.silentexec.android.voice.LocalRecognitionAvailability
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceModeOverlay(
    voiceController: VoiceController,
    isArabic: Boolean,
    onClose: () -> Unit
) {
    val state = voiceController.state
    var showVoiceSettings by remember { mutableStateOf(false) }
    val canListen = state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE
    val requestedArabic = state.requestedArabic ?: isArabic
    val showSetup = state.recognitionAvailability == LocalRecognitionAvailability.PROVIDER_UNAVAILABLE || state.languageUnavailable

    val smoothAmp by animateFloatAsState(
        targetValue = state.rmsAmplitude,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
        label = "voice_rms"
    )
    val infiniteTransition = rememberInfiniteTransition(label = "orb_breathe")
    val breathe by infiniteTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "orb_breathe_val"
    )
    val phaseRotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(9000),
            repeatMode = RepeatMode.Restart
        ),
        label = "orb_rot"
    )

    val statusText = when (state.phase) {
        VoicePhase.LISTENING -> if (isArabic) "أستمع إليك..." else "Listening..."
        VoicePhase.PAUSED_GENERATING -> if (isArabic) "متوقف مؤقتاً أثناء التوليد..." else "Paused while generating..."
        VoicePhase.SPEAKING -> if (isArabic) "يتحدث..." else "Speaking..."
        VoicePhase.IDLE -> if (!canListen) {
            if (isArabic) "الإملاء المحلي غير متاح" else "Offline dictation unavailable"
        } else if (isArabic) "اضغط على الدائرة للتحدث" else "Tap orb to speak"
    }

    val closeLabel = if (isArabic) "إغلاق" else "Close"
    val stopLabel = if (isArabic) "إيقاف" else "Stop"

    val orbActionLabel = when (state.phase) {
        VoicePhase.IDLE -> if (!canListen) null else if (isArabic) "ابدأ التحدث" else "Start speaking"
        VoicePhase.LISTENING -> if (isArabic) "أنهِ التسجيل" else "Finish recording"
        VoicePhase.SPEAKING -> if (isArabic) "أوقف القراءة الصوتية" else "Stop reading aloud"
        VoicePhase.PAUSED_GENERATING -> null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DesignTokens.OledObsidian.copy(alpha = 0.97f))
    ) {
        AmbientRadialGlow(
            isActive = state.phase != VoicePhase.IDLE,
            accentColor = DesignTokens.IndigoAccent,
            secondaryColor = DesignTokens.VioletAccent
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar: Settings + Close
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { showVoiceSettings = true },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                        tint = SilentExecColors.TextPrimaryDark
                    )
                }
                Text(
                    text = if (isArabic) "وضع الصوت التفاعلي" else "Voice Mode",
                    style = MaterialTheme.typography.titleMedium,
                    color = SilentExecColors.TextPrimaryDark
                )
                IconButton(
                    onClick = {
                        voiceController.cancelListening()
                        voiceController.stopSpeaking()
                        onClose()
                    },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = closeLabel }
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = null,
                        tint = SilentExecColors.TextPrimaryDark
                    )
                }
            }

            // Give transcript and status their own scroll area so Stop and Close stay visible.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(230.dp)
                        .then(
                            if (orbActionLabel == null) Modifier else Modifier
                                .semantics { contentDescription = orbActionLabel }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = orbActionLabel
                                ) {
                                    when (state.phase) {
                                        VoicePhase.SPEAKING -> voiceController.stopSpeaking()
                                        VoicePhase.LISTENING -> voiceController.stopListening()
                                        VoicePhase.IDLE -> voiceController.startListening(isArabic)
                                        VoicePhase.PAUSED_GENERATING -> Unit
                                    }
                                }
                        )
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val ampBoost = 1f + smoothAmp * 0.42f
                        val baseR = size.minDimension * 0.28f * breathe * ampBoost

                        // Outer ambient halo
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    DesignTokens.IndigoAccent.copy(alpha = 0.36f),
                                    DesignTokens.VioletAccent.copy(alpha = 0.14f),
                                    Color.Transparent
                                ),
                                center = Offset(cx, cy),
                                radius = baseR * 1.9f
                            ),
                            radius = baseR * 1.9f,
                            center = Offset(cx, cy)
                        )

                        // Concentric pulse rings
                        for (ring in 1..3) {
                            val ringR = baseR * (1.0f + ring * 0.22f + smoothAmp * 0.12f * ring)
                            drawCircle(
                                color = DesignTokens.VioletAccent.copy(alpha = (0.35f / ring).coerceIn(0.05f, 0.35f)),
                                radius = ringR,
                                center = Offset(cx, cy),
                                style = Stroke(width = 2.dp.toPx())
                            )
                        }

                        // Orbiting luminous particles
                        val particleCount = 12
                        for (i in 0 until particleCount) {
                            val angleRad = Math.toRadians((phaseRotation + i * (360f / particleCount)).toDouble())
                            val orbitR = baseR * (1.28f + smoothAmp * 0.25f)
                            val px = cx + (cos(angleRad) * orbitR).toFloat()
                            val py = cy + (sin(angleRad) * orbitR).toFloat()
                            drawCircle(
                                color = DesignTokens.VioletAccent.copy(alpha = 0.7f),
                                radius = (2.5f + smoothAmp * 2.5f).dp.toPx(),
                                center = Offset(px, py)
                            )
                        }

                        // Core orb
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFFA5B4FC),
                                    DesignTokens.IndigoAccent,
                                    Color(0xFF312E81)
                                ),
                                center = Offset(cx - baseR * 0.2f, cy - baseR * 0.2f),
                                radius = baseR * 1.15f
                            ),
                            radius = baseR,
                            center = Offset(cx, cy)
                        )
                    }
                }

                Text(
                    text = statusText,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = SilentExecColors.TextPrimaryDark
                )

                if (state.phase == VoicePhase.IDLE) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = { voiceController.selectRecognitionLanguage(true, isArabic) }, enabled = !requestedArabic) {
                            Text("العربية")
                        }
                        TextButton(onClick = { voiceController.selectRecognitionLanguage(false, isArabic) }, enabled = requestedArabic) {
                            Text("English")
                        }
                    }
                }

                if (state.liveTranscript.isNotBlank()) {
                    Surface(
                        shape = DesignTokens.CardShape,
                        color = DesignTokens.GlassCard,
                        border = BorderStroke(DesignTokens.HairlineBorder, DesignTokens.GlassBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = state.liveTranscript,
                            style = MaterialTheme.typography.bodyMedium,
                            color = SilentExecColors.TextPrimaryDark,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }

                if (!state.errorMessage.isNullOrBlank()) {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = SilentExecColors.Error,
                        textAlign = TextAlign.Center
                    )
                }
                if (showSetup && state.phase == VoicePhase.IDLE) {
                    TextButton(onClick = { voiceController.openVoiceInputSettings(isArabic) }) {
                        Text(if (isArabic) "فتح إعدادات الإدخال الصوتي" else "Open voice input settings")
                    }
                    TextButton(onClick = { voiceController.refreshRecognitionAvailability(isArabic) }) {
                        Text(if (isArabic) "إعادة التحقق" else "Recheck offline recognizer")
                    }
                }
            }

            // Bottom Controls: Mic / Stop
            Row(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 16.dp)
            ) {
                if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.SPEAKING) {
                    FilledIconButton(
                        onClick = {
                            voiceController.stopListening()
                            voiceController.stopSpeaking()
                        },
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = SilentExecColors.Error),
                        modifier = Modifier
                            .size(64.dp)
                            .springPressScale()
                            .semantics { contentDescription = stopLabel }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                } else {
                    FilledIconButton(
                        onClick = { voiceController.startListening(isArabic) },
                        enabled = state.phase == VoicePhase.IDLE && canListen,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = DesignTokens.IndigoAccent),
                        modifier = Modifier
                            .size(64.dp)
                            .springPressScale()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = if (isArabic) "تحدث" else "Speak",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }
        }
    }

    if (showVoiceSettings) {
        val voices = remember(showVoiceSettings) { voiceController.availableVoices() }
        ModalBottomSheet(
            onDismissRequest = { showVoiceSettings = false },
            containerColor = DesignTokens.GlassCard
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isArabic) "النطق التلقائي للردود" else "Auto-Speak Replies (TTS)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = state.autoSpeakEnabled,
                        onCheckedChange = { state.autoSpeakEnabled = it }
                    )
                }

                Column {
                    Text(
                        text = if (isArabic) {
                            "سرعة النطق: ${String.format("%.2fx", state.speechRate)}"
                        } else {
                            "Speech Rate: ${String.format("%.2fx", state.speechRate)}"
                        },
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
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { state.selectedVoiceName = v.name }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.selectedVoiceName == v.name,
                                onClick = { state.selectedVoiceName = v.name }
                            )
                            Text(
                                text = "${v.locale.displayLanguage} (${v.name.takeLast(16)})",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}
