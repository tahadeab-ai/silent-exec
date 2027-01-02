package com.silentexec.android.voice

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Source-only routing checks supplement the pure action receipt tests, not platform execution. */
class VoicePrimaryActionSourceContractTest {
    private fun source(path: String): String {
        val relative = "java/com/silentexec/android/$path"
        return sequenceOf(
            File("src/main/$relative"),
            File("app/src/main/$relative"),
            File("android-agent/app/src/main/$relative"),
        ).firstOrNull { it.isFile }?.readText() ?: error("Missing exact source")
    }

    @Test fun rendererCapturesOneReceiptAndBothKeyedButtonsUseOnlySameCallback() {
        val overlay = source("ui/components/VoiceModeOverlay.kt")
        val wrapper = overlay.substringBefore("internal fun VoiceModeOverlayContent(")
        val content = overlay.substringAfter("internal fun VoiceModeOverlayContent(")
        assertTrue(wrapper.contains("val rendered = voiceController.primaryRender"))
        assertTrue(wrapper.contains("onPrimary = { voiceController.dispatchPrimary(rendered.receipt) }"))
        assertEquals(2, content.split("key(primaryKey) {").size - 1)
        assertEquals(2, content.split("onClick = onPrimary,").size - 1)
        assertFalse(content.contains("voiceController"))
        assertFalse(overlay.contains("startListening("))
        assertFalse(content.contains("stopListening("))
        assertFalse(content.contains("stopSpeaking("))
    }

    @Test fun controllerExactClaimPrecedesOnlyThreeExistingLocalRoutes() {
        val controller = source("voice/VoiceController.kt")
        val dispatch = controller.substringAfter("internal fun dispatchPrimary(receipt: Any?) {")
            .substringBefore("/** Explicit language selection;")
        val claim = dispatch.indexOf("val action = primary.claim(")
        val route = dispatch.indexOf("when (action)")
        assertTrue(claim >= 0 && route > claim)
        assertTrue(dispatch.substringBefore("val action").contains("val ownerCurrent = state.isOverlayOpen && primaryOwnerCurrent()"))
        assertTrue(dispatch.contains("ownerCurrent, primaryStartAllowed(), isArabicUi()"))
        assertTrue(dispatch.contains("val captureIdentity = capture.currentIdentity()"))
        assertTrue(dispatch.contains("val playbackIdentity = playback.currentIdentity()"))
        assertTrue(dispatch.contains("receipt, state.phase, captureIdentity, playbackIdentity,"))
        assertTrue(dispatch.contains("VoicePrimaryPresentation.START -> startListening(isArabicUi())"))
        assertTrue(dispatch.contains("VoicePrimaryPresentation.FINISH_CAPTURE -> stopListening()"))
        assertTrue(dispatch.contains("VoicePrimaryPresentation.STOP_PLAYBACK -> if (playbackIdentity != null) stopPrimaryPlayback(playbackIdentity) else Unit"))
        assertTrue(controller.contains("private fun startListening(preferArabic: Boolean)"))
        val initial = controller.substringAfter("internal fun startInitialOwnedVoice(origin: Any) {")
            .substringBefore("/** The receipt is consumed")
        assertTrue(initial.indexOf("primary.claimInitial(") in 0 until initial.indexOf("startListening("))
        assertTrue(initial.contains("val allowed = state.isOverlayOpen && primaryStartAllowed()"))
    }

    @Test fun activityOwnerAndLifecycleRemainExplicitAndNoGrantAutoStart() {
        val activity = source("ui/MainActivity.kt")
        val constructor = activity.substringAfter("voiceController = VoiceController(").substringBefore("runCatching")
        assertTrue(constructor.contains("isCurrentPrimaryOwner = ::ownsPrimaryVoiceActivity"))
        val owner = activity.substringAfter("private fun ownsPrimaryVoiceActivity(): Boolean =")
            .substringBefore("private fun currentVoiceDraftScope()")
        assertTrue(owner.contains("Looper.myLooper() === Looper.getMainLooper() && ownsVoiceDraftActivity()"))
        assertTrue(owner.contains("hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)"))
        val composer = activity.substringAfter("private fun onVoiceButtonClicked() {")
            .substringBefore("private fun selectPreset(")
        assertTrue(composer.indexOf("!ownsPrimaryVoiceActivity()") in 0 until composer.indexOf("beforeLocalLaunchScopeMutation()"))
        assertTrue(composer.contains("if (!ownsPrimaryVoiceActivity()) return\n            recordAudioLauncher.launch("))
        assertTrue(constructor.contains("voiceDraftFence.currentOrigin(currentVoiceDraftScope()) === origin"))
        assertTrue(constructor.contains("ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED"))
        val pause = activity.substringAfter("override fun onPause() {").substringBefore("override fun onNewIntent")
        val destroy = activity.substringAfter("override fun onDestroy() {").substringBefore("private fun syncStateFromSettings")
        assertTrue(pause.indexOf("voiceController?.revokePrimaryActions()") in 0 until pause.indexOf("super.onPause()"))
        assertTrue(destroy.indexOf("voiceController?.revokePrimaryActions()") in 0 until destroy.indexOf("super.onDestroy()"))
        val callback = activity.substringAfter("private val recordAudioLauncher = registerForActivityResult(")
            .substringBefore("private val notificationsPermissionLauncher = registerForActivityResult(")
        assertFalse(callback.contains("startInitialOwnedVoice"))
        assertFalse(callback.contains("openOwnedVoiceDraftOverlay"))
        assertFalse(callback.contains("dispatchPrimary"))
    }
    @Test fun guardedStartNeverStopsUnownedResourcesAndFailedPlaybackStopHolds() {
        val controller = source("voice/VoiceController.kt")
        val startAllowed = controller.substringAfter("private fun primaryStartAllowed(): Boolean {")
            .substringBefore("private fun publishPrimary()")
        assertTrue(startAllowed.contains("!primaryPlaybackHold.isHeld"))
        val start = controller.substringAfter("private fun startListening(preferArabic: Boolean) {")
            .substringBefore("/** Explicit retry only:")
        // Start failure cleanup remains exact to the just-admitted capture.
        val beforeLaunch = start.substringBefore("capture.launch(")
        assertFalse(beforeLaunch.contains("stopSpeaking()"))
        assertFalse(beforeLaunch.contains("cancelListening()"))
        assertEquals(2, beforeLaunch.split("speechRecognizer != null").size - 1)
        val stop = controller.substringAfter("private fun stopPrimaryPlayback(target: String) {")
            .substringBefore("private fun clearPrimaryPlaybackNoticeIfSettled()")
        val api = stop.indexOf("tts?.stop() == TextToSpeech.SUCCESS")
        assertTrue(stop.indexOf("playback.currentIdentity() !== target") in 0 until api)
        val failure = stop.substringAfter("if (!stopped || playback.currentIdentity() !== target)")
            .substringBefore("primaryPlaybackHold.engineStopResult(true)")
        assertTrue(failure.contains("primaryPlaybackHold.failedStop(target)"))
        assertTrue(failure.contains("return"))
        assertFalse(failure.contains("playback.cancel()"))
        assertTrue(stop.indexOf("primaryPlaybackHold.engineStopResult(true)") in 0 until stop.indexOf("playback.cancel()"))
    }

}
