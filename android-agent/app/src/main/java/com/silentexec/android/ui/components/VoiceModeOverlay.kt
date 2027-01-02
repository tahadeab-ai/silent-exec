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
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.silentexec.android.voice.LocalPlaybackSession
import com.silentexec.android.voice.LocalVoiceCatalog
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.voice.VoicePhase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    val isActive = state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.SPEAKING
    val canStart = state.phase == VoicePhase.IDLE && canListen
    val statusText = when (state.phase) {
        VoicePhase.LISTENING -> if (isArabic) "أستمع إليك..." else "Listening..."
        VoicePhase.PAUSED_GENERATING -> if (isArabic) "متوقف مؤقتاً أثناء التوليد..." else "Paused while generating..."
        VoicePhase.SPEAKING -> if (isArabic) "يتحدث..." else "Speaking..."
        VoicePhase.IDLE -> if (!canListen) {
            if (isArabic) "الإملاء المحلي غير متاح" else "Offline dictation unavailable"
        } else if (isArabic) "اضغط على الميكروفون للتحدث" else "Tap the microphone to speak"
    }
    val actionLabel = when (state.phase) {
        VoicePhase.LISTENING -> if (isArabic) "أنهِ التسجيل" else "Finish recording"
        VoicePhase.SPEAKING -> if (isArabic) "أوقف القراءة الصوتية" else "Stop reading aloud"
        else -> if (isArabic) "ابدأ التحدث" else "Start speaking"
    }
    val onVoiceAction: () -> Unit = {
        when (state.phase) {
            VoicePhase.LISTENING -> voiceController.stopListening()
            VoicePhase.SPEAKING -> voiceController.stopSpeaking()
            VoicePhase.IDLE -> if (canListen) voiceController.startListening(isArabic) else Unit
            VoicePhase.PAUSED_GENERATING -> Unit
        }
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
                onClick = {
                    voiceController.cancelListening()
                    voiceController.stopSpeaking()
                    onClose()
                },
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
                    FilledIconButton(
                        onClick = onVoiceAction,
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
                                onClick = { if (!selected) voiceController.selectRecognitionLanguage(arabic, isArabic) }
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
                    onClick = { voiceController.openVoiceInputSettings(isArabic) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (isArabic) "فتح إعدادات الإدخال الصوتي" else "Open voice input settings")
                }
                TextButton(
                    onClick = { voiceController.refreshRecognitionAvailability(isArabic) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (isArabic) "إعادة التحقق" else "Recheck offline recognizer")
                }
            }
        }

        // Keep a clearly labelled primary action within reach even when content is scrolled.
        Button(
            onClick = if (isActive) {
                { voiceController.stopListening(); voiceController.stopSpeaking() }
            } else {
                onVoiceAction
            },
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
                else { if (isArabic) "تحدث" else "Speak" },
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }

    if (showVoiceSettings && allowSettingsSheet) {
        val readiness = voiceController.playbackReadiness
        var refreshToken by remember(voiceController) { mutableStateOf(Any()) }
        // The sheet owns this result. Changing readiness or the explicit refresh token
        // discards the old result; closing the sheet disposes its effect and state.
        val request = refreshToken
        var catalog by remember(voiceController, readiness, request) {
            mutableStateOf(LocalVoiceCatalog.beforeRead(readiness))
        }
        LaunchedEffect(voiceController, readiness, request) {
            currentCoroutineContext().ensureActive()
            if (readiness == LocalPlaybackSession.Readiness.READY &&
                showVoiceSettings && refreshToken === request &&
                voiceController.playbackReadiness == readiness
            ) {
                val queried = voiceController.queryOfflineVoiceCatalog()
                currentCoroutineContext().ensureActive()
                if (showVoiceSettings && refreshToken === request &&
                    voiceController.playbackReadiness == readiness
                ) catalog = queried
            }
        }
        // Start expanded: both locale summaries and the refresh action should
        // not sit behind the partial sheet or a long list of voice options.
        ModalBottomSheet(
            onDismissRequest = { showVoiceSettings = false },
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            val displayedCatalog = catalog
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (isArabic) "إعدادات الصوت" else "Voice Settings",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = if (isArabic) "القراءة بصوت عالٍ (محليًا)" else "Read aloud (offline)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                when (val current = displayedCatalog) {
                    LocalVoiceCatalog.Initializing -> Text(
                        if (isArabic) "جارٍ تهيئة محرك قراءة النص." else "Starting the text-to-speech engine.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    LocalVoiceCatalog.Checking -> Text(
                        if (isArabic) "جارٍ التحقق من الأصوات المحلية." else "Checking installed offline voices.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    LocalVoiceCatalog.EngineUnavailable -> Text(
                        if (isArabic) "محرك قراءة النص غير متاح. تحقّق من إعدادات تحويل النص إلى كلام في الهاتف ثم أعد فتح التطبيق."
                        else "Text-to-speech is unavailable. Check phone text-to-speech settings, then reopen the app.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    LocalVoiceCatalog.QueryUnavailable -> Text(
                        if (isArabic) "تعذّر التحقق من الأصوات المحلية. أعد التحقق أو راجع إعدادات تحويل النص إلى كلام في الهاتف."
                        else "Could not check offline voices. Recheck or review phone text-to-speech settings.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    is LocalVoiceCatalog.Ready -> {
                        // Both totals are independent of the language filter or page.
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val groups = if (isArabic) listOf(
                                "العربية" to current.arabic, "الإنجليزية" to current.english
                            ) else listOf(
                                "English" to current.english, "Arabic" to current.arabic
                            )
                            groups.forEach { (language, group) ->
                                Text(
                                    text = if (isArabic) "$language: ${group.count} أصوات محلية"
                                    else "$language: ${group.count} offline voices",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (current.english.count == 0 || current.arabic.count == 0) {
                                Text(
                                    if (isArabic) "اللغات التي تعرض صفر أصوات تحتاج إلى حزمة أصوات دون اتصال. راجع إعدادات تحويل النص إلى كلام في الهاتف."
                                    else "Languages with zero voices need an offline voice pack. Check phone text-to-speech settings.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                TextButton(
                    onClick = { refreshToken = Any() },
                    enabled = readiness == LocalPlaybackSession.Readiness.READY &&
                        displayedCatalog != LocalVoiceCatalog.Checking,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(if (isArabic) "إعادة التحقق من أصوات القراءة المحلية" else "Recheck offline voices")
                }
                if (displayedCatalog is LocalVoiceCatalog.Ready) {
                    LocalVoiceOptions(
                        catalog = displayedCatalog,
                        isArabic = isArabic,
                        selectedName = state.selectedVoiceName,
                        onSelect = { state.selectedVoiceName = it }
                    )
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
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}


/** Local presentation controls only; switching filter/page does not query the engine. */
@Composable
private fun LocalVoiceOptions(
    catalog: LocalVoiceCatalog.Ready,
    isArabic: Boolean,
    selectedName: String,
    onSelect: (String) -> Unit
) {
    // Restore the language of an existing choice when unambiguous. Otherwise
    // default to the UI locale, not the unrelated dictation language.
    var arabicFilter by remember(catalog, isArabic) {
        val selectedArabic = catalog.arabic.options.any { it.name == selectedName }
        val selectedEnglish = catalog.english.options.any { it.name == selectedName }
        mutableStateOf(if (selectedArabic != selectedEnglish) selectedArabic else isArabic)
    }
    val group = if (arabicFilter) catalog.arabic else catalog.english
    var page by remember(catalog, arabicFilter) {
        mutableStateOf(group.pageContaining(selectedName))
    }
    val pageCount = group.pageCount
    val currentPage = if (pageCount == 0) 0 else page.coerceIn(0, pageCount - 1)

    Text(
        text = if (isArabic) "اختيار صوت القراءة" else "Choose a read-aloud voice",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val filters = if (isArabic) listOf(true to "أصوات عربية", false to "أصوات إنجليزية")
        else listOf(false to "English voices", true to "Arabic voices")
        filters.forEach { (arabic, label) ->
            val selected = arabicFilter == arabic
            Row(
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = { arabicFilter = arabic }
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (pageCount == 0) {
        Text(
            if (isArabic) "لا توجد أصوات للاختيار في هذه اللغة." else "No voices to choose in this language.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        if (group.count > group.options.size) {
            Text(
                if (isArabic) "الخيارات المعروضة: ${group.options.size} من أصل ${group.count}."
                else "Available choices: ${group.options.size} of ${group.count}.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (pageCount > 1) {
            Text(
                if (isArabic) "الصفحة ${currentPage + 1} من $pageCount" else "Page ${currentPage + 1} of $pageCount",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { if (currentPage > 0) page = currentPage - 1 },
                    enabled = currentPage > 0,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text(if (isArabic) "السابق" else "Previous voices") }
                OutlinedButton(
                    onClick = { if (currentPage < pageCount - 1) page = currentPage + 1 },
                    enabled = currentPage < pageCount - 1,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text(if (isArabic) "التالي" else "Next voices") }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            group.pageAt(currentPage).forEach { voice ->
                val selected = selectedName == voice.name
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelect(voice.name) }
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(
                        text = voice.name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}
