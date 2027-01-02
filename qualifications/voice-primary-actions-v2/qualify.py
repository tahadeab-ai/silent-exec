#!/usr/bin/env python3
"""Exact synthetic JVM qualification staging. No device, native, model or release work."""
import hashlib
import json
import os
import stat
import subprocess
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

SPEC = json.loads(r'''{"repo":"tahadeab-ai/silent-exec","base":"844f50301ed4c0943f360dd807e1f89d36a313bd","branch":"refs/heads/qual/voice-primary-actions-844f5030-v2","harness":"qualifications/voice-primary-actions-v2/qualify.py","workflow":".github/workflows/android-voice-primary-actions-qualification.yml","payloads":{"android-agent/app/src/main/java/com/silentexec/android/voice/VoicePrimaryActionFence.kt":{"status":"A","pre":null,"post":{"bytes":5457,"git":"74565e01b79a46141d0bd20f476a96e6a52cc108","sha256":"3bbf9548bd69fcd952d8daf9288300f60f5ba4eb08d71e7fb54637f27899e945"},"carrier":"qualifications/voice-primary-actions-v2/file1.kt.fixture","encoding":"raw","carrier_digest":{"bytes":5457,"git":"74565e01b79a46141d0bd20f476a96e6a52cc108","sha256":"3bbf9548bd69fcd952d8daf9288300f60f5ba4eb08d71e7fb54637f27899e945"}},"android-agent/app/src/main/java/com/silentexec/android/voice/VoiceController.kt":{"status":"M","pre":{"bytes":18313,"git":"6427b4b454a5de6d3ec803dee5149c0995e6f7cf","sha256":"199ed723d4d0ccd267330bbd3a3d24984c8d9415e91ecd4cc75b2717ddd0e3cd"},"post":{"bytes":27074,"git":"7c67b062495af11848b54ace3415763984493ae9","sha256":"3cfc7d2b96043d1806cd8713e4bb1635efdf131ef9334c33edd9c2a1f4ee4899"},"carrier":"qualifications/voice-primary-actions-v2/file2.kt.fixture","encoding":"raw","carrier_digest":{"bytes":27074,"git":"7c67b062495af11848b54ace3415763984493ae9","sha256":"3cfc7d2b96043d1806cd8713e4bb1635efdf131ef9334c33edd9c2a1f4ee4899"}},"android-agent/app/src/main/java/com/silentexec/android/voice/VoiceCaptureFence.kt":{"status":"M","pre":{"bytes":1781,"git":"38cccee15130bd13181732b04c6f3c83179bfbfd","sha256":"14ab6fe082b8c780ae628124beff8fd06e2b9be7ce1ef0d5434c28ba641dfbf0"},"post":{"bytes":1886,"git":"f11280e30c94671fff020f52ebe65e7ef5809a9c","sha256":"05a08193fa760192dbfb4cc4e5976531d2f128815e35cdba0ce204cb5f5f1354"},"carrier":"qualifications/voice-primary-actions-v2/file3.kt.fixture","encoding":"raw","carrier_digest":{"bytes":1886,"git":"f11280e30c94671fff020f52ebe65e7ef5809a9c","sha256":"05a08193fa760192dbfb4cc4e5976531d2f128815e35cdba0ce204cb5f5f1354"}},"android-agent/app/src/main/java/com/silentexec/android/voice/LocalPlaybackSession.kt":{"status":"M","pre":{"bytes":4688,"git":"3a55680a65a8cbcd642a93aa03c1b895a493b889","sha256":"307d2dfb61fcf56dce8821c8d23c1f22f998d99a5e68dccc10e5406ba3e32abf"},"post":{"bytes":4759,"git":"724ffb56227e9589f83e893557276db2549e7262","sha256":"f6ac0f468e584e1d212392057e1c97b995991c06b890911a2c3b99060e61172b"},"carrier":"qualifications/voice-primary-actions-v2/file4.kt.fixture","encoding":"raw","carrier_digest":{"bytes":4759,"git":"724ffb56227e9589f83e893557276db2549e7262","sha256":"f6ac0f468e584e1d212392057e1c97b995991c06b890911a2c3b99060e61172b"}},"android-agent/app/src/main/java/com/silentexec/android/ui/VoiceDraftOwnership.kt":{"status":"M","pre":{"bytes":3137,"git":"1c49952d466a8719ed7301912367a5474830912e","sha256":"bb5bd54e7f1428994e5cb62c6e242360fadfa96c8604d8b8a50b0477849b77f6"},"post":{"bytes":3559,"git":"ac55357d53c2c594400bdb191f12801058eaddef","sha256":"c536ca51e6d4bfb5a4f472e8d175dc19713e4383dcbe24ca71a5a3f0271fa3d5"},"carrier":"qualifications/voice-primary-actions-v2/file5.kt.fixture","encoding":"raw","carrier_digest":{"bytes":3559,"git":"ac55357d53c2c594400bdb191f12801058eaddef","sha256":"c536ca51e6d4bfb5a4f472e8d175dc19713e4383dcbe24ca71a5a3f0271fa3d5"}},"android-agent/app/src/main/java/com/silentexec/android/ui/MainActivity.kt":{"status":"M","pre":{"bytes":241555,"git":"64727d2e23f3cd392eafc89902117517cd757fbe","sha256":"f59743ecf8a7bd430ad24170d51871589e149a9762a0bd77149e3c74f8b30762"},"post":{"bytes":242897,"git":"017b03aa30ddf237925763a58dc4bbce0bb5014c","sha256":"9cb57b41ff4d9c9aaa26f8c4c72955c2516ef94a1be798aef091447f68836baf"},"carrier":"qualifications/voice-primary-actions-v2/file6.patch.json.fixture","encoding":"literal","carrier_digest":{"bytes":8332,"git":"bb7dc796e619e2d1e82ba4c0bdfcd6b4dce29a42","sha256":"40f31fa0672a288942e91a9406de8fedabd309caddf279ac8fba849b7858af6e"}},"android-agent/app/src/main/java/com/silentexec/android/ui/components/VoiceModeOverlay.kt":{"status":"M","pre":{"bytes":17295,"git":"f1701af926f2f456a33b79fc5bce4d2c6503252b","sha256":"b66699aa60ca11a985e96a5d24243c75af4b8e7ed93b360ffa942c1b5034e27b"},"post":{"bytes":19213,"git":"919a8760547303914a69282e2cfdaac4d7fd4642","sha256":"85a12cdfd384f618ccd103887dca40602af447de0a299973eb3cbd8a52a53f51"},"carrier":"qualifications/voice-primary-actions-v2/file7.kt.fixture","encoding":"raw","carrier_digest":{"bytes":19213,"git":"919a8760547303914a69282e2cfdaac4d7fd4642","sha256":"85a12cdfd384f618ccd103887dca40602af447de0a299973eb3cbd8a52a53f51"}},"android-agent/app/src/androidTest/java/com/silentexec/android/ChatMarkdownUiTest.kt":{"status":"M","pre":{"bytes":249407,"git":"0088d6ea1041374b8b2ed45b751803ad58fe0797","sha256":"78594a89ec66b9a60f27b3d0b59120ba5192cd0b4d0c60d0d18f82f15137d5eb"},"post":{"bytes":251462,"git":"46ae2c790c4a377c9505c65c92d7ee15e8d39b3a","sha256":"a06a026892007e2808e3cc76ad6e5913d55ef8978d88a14f5e3a049937b32966"},"carrier":"qualifications/voice-primary-actions-v2/file8.patch.json.fixture","encoding":"literal","carrier_digest":{"bytes":12000,"git":"655c0291291e344e89ecdf38ec91aba007bc968d","sha256":"560eeb85efa250cc386878d4ce62a55645ef82f41685a24a7406c59f7523092e"}},"android-agent/app/src/test/java/com/silentexec/android/MicrophonePermissionSourceContractTest.kt":{"status":"M","pre":{"bytes":6242,"git":"f0ba5570bc7f7ba111276cd7e35345d777992080","sha256":"61a966cbb205c78ba95eac7113ed331f021e4d77d681789443a650f24f566f88"},"post":{"bytes":6801,"git":"36744a477d170491720a90c1027f1cfaf9bf8f7d","sha256":"b0624d875252cb60c13326cf3c5bd31998ab09f63f27ce12c59f03af5574c46b"},"carrier":"qualifications/voice-primary-actions-v2/file9.kt.fixture","encoding":"raw","carrier_digest":{"bytes":6801,"git":"36744a477d170491720a90c1027f1cfaf9bf8f7d","sha256":"b0624d875252cb60c13326cf3c5bd31998ab09f63f27ce12c59f03af5574c46b"}},"android-agent/app/src/test/java/com/silentexec/android/ui/VoiceDraftOwnershipTest.kt":{"status":"M","pre":{"bytes":6486,"git":"c881c5d59a16af507bcf64fde0767ed6017fda5e","sha256":"d2c0b515c0bc8efe468639bb6ff77aa77550a03cc859471446f978d5ce373eb6"},"post":{"bytes":7390,"git":"ac0d554a55ccf3ffd63df63e6b8fbe5662573d55","sha256":"6cd5adb19a9d44af5537761e2da3e182dd356874a5014c8bceecef1d1da120c0"},"carrier":"qualifications/voice-primary-actions-v2/file10.kt.fixture","encoding":"raw","carrier_digest":{"bytes":7390,"git":"ac0d554a55ccf3ffd63df63e6b8fbe5662573d55","sha256":"6cd5adb19a9d44af5537761e2da3e182dd356874a5014c8bceecef1d1da120c0"}},"android-agent/app/src/test/java/com/silentexec/android/voice/VoicePrimaryActionFenceTest.kt":{"status":"A","pre":null,"post":{"bytes":10660,"git":"ceec1462cb603136b068e0370ea6fe8a3ef2688c","sha256":"c589eaec0fecae759654c26c410d7df04e3c6cc704d291a12201228c69f73ee2"},"carrier":"qualifications/voice-primary-actions-v2/file11.kt.fixture","encoding":"raw","carrier_digest":{"bytes":10660,"git":"ceec1462cb603136b068e0370ea6fe8a3ef2688c","sha256":"c589eaec0fecae759654c26c410d7df04e3c6cc704d291a12201228c69f73ee2"}},"android-agent/app/src/test/java/com/silentexec/android/voice/VoicePrimaryActionSourceContractTest.kt":{"status":"A","pre":null,"post":{"bytes":7333,"git":"053a98a7a314051bdf12995ff93c0730bc8d3fa7","sha256":"34e5a65ffc3ee258428b85f6c46c45dc085a9fc094c3c67724ff2b6bc49b8579"},"carrier":"qualifications/voice-primary-actions-v2/file12.kt.fixture","encoding":"raw","carrier_digest":{"bytes":7333,"git":"053a98a7a314051bdf12995ff93c0730bc8d3fa7","sha256":"34e5a65ffc3ee258428b85f6c46c45dc085a9fc094c3c67724ff2b6bc49b8579"}}},"pins":{"android-agent/app/src/main/java/com/silentexec/android/voice/VoiceController.kt":"6427b4b454a5de6d3ec803dee5149c0995e6f7cf","android-agent/app/src/main/java/com/silentexec/android/voice/VoiceCaptureFence.kt":"38cccee15130bd13181732b04c6f3c83179bfbfd","android-agent/app/src/main/java/com/silentexec/android/voice/LocalPlaybackSession.kt":"3a55680a65a8cbcd642a93aa03c1b895a493b889","android-agent/app/src/main/java/com/silentexec/android/ui/VoiceDraftOwnership.kt":"1c49952d466a8719ed7301912367a5474830912e","android-agent/app/src/main/java/com/silentexec/android/ui/MainActivity.kt":"64727d2e23f3cd392eafc89902117517cd757fbe","android-agent/app/src/main/java/com/silentexec/android/ui/components/VoiceModeOverlay.kt":"f1701af926f2f456a33b79fc5bce4d2c6503252b","android-agent/app/src/androidTest/java/com/silentexec/android/ChatMarkdownUiTest.kt":"0088d6ea1041374b8b2ed45b751803ad58fe0797","android-agent/app/src/test/java/com/silentexec/android/MicrophonePermissionSourceContractTest.kt":"f0ba5570bc7f7ba111276cd7e35345d777992080","android-agent/app/src/test/java/com/silentexec/android/ui/VoiceDraftOwnershipTest.kt":"c881c5d59a16af507bcf64fde0767ed6017fda5e","android-agent/app/src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt":"19a78452a50de37493d87fec1e9d4ede65700a20","android-agent/app/src/main/java/com/silentexec/android/ui/ChatState.kt":"40b0b22e230e8a10ab0eb1f66b6623c8a7a514eb","android-agent/app/src/main/java/com/silentexec/android/ui/SessionRuntimeOwner.kt":"bfa06c86ca86e3a8626f93935231ed6c84bf05b6","android-agent/app/src/main/java/com/silentexec/android/ui/SilentExecSessionViewModel.kt":"64dc0b4da2ff9ddad470882477e0c2b9f01cc9ce","android-agent/app/src/main/java/com/silentexec/android/nlp/ProcessRuntimeOwnership.kt":"f08a651fc202e59ee8fd519039b8a704b9fa6c51","android-agent/app/src/test/java/com/silentexec/android/VoiceCaptureFenceTest.kt":"2a127284efde11a6d4c80e1a824135189b1fa06a","android-agent/app/src/test/java/com/silentexec/android/voice/LocalPlaybackSessionTest.kt":"492d3e632fda39283f16ab9f49ae9de36c50bc56","android-agent/app/src/test/java/com/silentexec/android/voice/VoiceCapabilityDiagnosticsTest.kt":"f8e4c345ef6239b9a115fbcf66081faf8678f0d5","android-agent/app/src/test/java/com/silentexec/android/V590VoiceAndUiTest.kt":"f79f49bce0dc369a3f6f8a2a283147592de6853f","android-agent/app/build.gradle.kts":"ae8baaf4661f091a0aa44b96165e75f233597e8c","android-agent/build.gradle.kts":"0f9dc4e28f41df88fd4ee9ed7e7cd90ab4c8d0c6","android-agent/settings.gradle.kts":"975d22096a1ad52f291f7b7ba83368e80a08a207","android-agent/gradle.properties":"f0a2e55f89e383466d2c6b481c8c468a3aa0b13d","android-agent/gradle/wrapper/gradle-wrapper.properties":"c99f97449423e41b3d152e2af4cb576b580bb390","android-agent/gradle/wrapper/gradle-wrapper.jar":"a4b76b9530d66f5e68d973ea569d8e19de379189","android-agent/gradlew":"d95bf6131dc41079a1665889f84d4cfec92a2bc1",".github/workflows/android-ci.yml":"9ecbfdf77242f3692552ba2208f563b28f77b3ac","android-agent/app/src/main/AndroidManifest.xml":"c23918038552d7be9b84f1e158e5f24c4ccd66f1","android-agent/app/src/main/cpp/llama_jni.cpp":"09d5a4fe6a2d3c8ee1e513f9d45b6418608d620e"},"expected":{"com.silentexec.android.voice.VoicePrimaryActionFenceTest":["stableRenderAndDuplicateSharedPrimaryDispatchExactlyOnce","oldStartAndFinishCannotReplayAfterIdleAba","sameSpeakingPhaseWithReplacementUtteranceRejectsOldStop","oldOverlayCannotBorrowSamePhaseReplacement","exactStartDeniedOnLostOwnerPermissionOrDraftCannotBeReplayed","idleWithExactCapturePendingIsFinishingAndCannotRestart","exactStoppingActionDoesNotDependOnDraftOrRecordPermission","initialFreshComposerAdmissionIsSeparateAndOneUse","invalidatedOrDeniedInitialCannotResumeOnLaterGrantOrFocus","staleTerminalFromActualLocalFenceCannotPublishOrRetireNewReceipt","localeAndOwnerPresentationChangesInvalidateBeforeDispatch","failedPrimaryStopRetainsHoldDespiteIdleAndWrongTerminal","ambiguousPrimaryStopHoldRequiresSuccessfulSameEngineStop","failedPrimaryStopAllowsOnlyFreshExactStopRetryUntilSettled"],"com.silentexec.android.voice.VoicePrimaryActionSourceContractTest":["rendererCapturesOneReceiptAndBothKeyedButtonsUseOnlySameCallback","controllerExactClaimPrecedesOnlyThreeExistingLocalRoutes","activityOwnerAndLifecycleRemainExplicitAndNoGrantAutoStart","guardedStartNeverStopsUnownedResourcesAndFailedPlaybackStopHolds"],"com.silentexec.android.ui.VoiceDraftOwnershipTest":["readingExactOriginNeverConsumesAndReplacementCannotReuseIdentity","matchingOwnerConsumesExactlyOnce","missingClosedOrRevokedOwnerCannotDeliver","editedDraftDeniesAndCannotResumeOldOwner","sameTextAfterEditingStillRequiresFreshRevision","sessionRoundTripInvalidatesSameDraftAndRevision","historyClearAttemptInvalidatesOriginalScopeEvenOnFailure","unhydratedOrIneligibleConversationCannotArm","attachmentChangesDenyEvenWithUnchangedText","pauseRevokesAndLateCallbacksCannotRearmUntilForegroundReturns","staleRenderedVoiceClickCannotRequestPermissionOrOpenAnotherChat"],"com.silentexec.android.MicrophonePermissionSourceContractTest":["grantAndDenialCallbackOnlyUpdatePermissionAndReportFeedback","settingsRequestDoesNotStartVoiceAndFreshMicTapStillRequiresActualPermission"],"com.silentexec.android.VoiceCaptureFenceTest":["playbackOnlyAcceptsTheCurrentUtteranceOnce","stoppedPlaybackRejectsDelayedCallbacks","delayedFinalCannotSubmitAfterClosing","onlyTheCurrentCaptureCanReleaseTheRecognizerOnce","failedPlatformCaptureClearsTokenAndAllowsRetry","automaticSpeechDoesNotInterruptCaptureOrWaitingForFinal","latestCaptureAcceptsOnlyOneFinal","transcriptsAppendToTheDraftWithoutReplacingTypedText"],"com.silentexec.android.voice.LocalPlaybackSessionTest":["initPendingAndFailedNeverReachEngine","inputRateAndQueueFailuresAreDistinctAndFailClosed","callbackCurrentOnlyAndTerminalKindsAreDistinct","explicitCancelAndDestroyFenceOutstandingCallbacksAndLateInitialization","fixedMessagesUseUiLanguageNotPayload"],"com.silentexec.android.voice.VoiceCapabilityDiagnosticsTest":["changingRecognitionLanguageClearsOnlyPreviousLanguageError","changingRecognitionLanguagePreservesProviderErrorEvenAfterLanguageError","olderAndroidDoesNotProbeUnsupportedApi","missingOrThrowingProviderIsNotAnOfflineRecognizer","compatibleProviderCanBeRecheckedAfterSetup"],"com.silentexec.android.V590VoiceAndUiTest":["testA_voiceLocaleDetectionArabicVsEnglish","testB_stripMarkdownForSpeechProducesNaturalText"]},"request":[":app:testDebugUnitTest","--tests","com.silentexec.android.voice.VoicePrimaryActionFenceTest","--tests","com.silentexec.android.voice.VoicePrimaryActionSourceContractTest","--tests","com.silentexec.android.ui.VoiceDraftOwnershipTest","--tests","com.silentexec.android.MicrophonePermissionSourceContractTest","--tests","com.silentexec.android.VoiceCaptureFenceTest","--tests","com.silentexec.android.voice.LocalPlaybackSessionTest","--tests","com.silentexec.android.voice.VoiceCapabilityDiagnosticsTest","--tests","com.silentexec.android.V590VoiceAndUiTest"],"graph":"// Exact pure JVM task graph from actual writer qualification 53264234614.\ndef expected = [\":app:preBuild\",\":app:preDebugBuild\",\":app:checkKotlinGradlePluginConfigurationErrors\",\":app:compileDebugAidl\",\":app:dataBindingMergeDependencyArtifactsDebug\",\":app:generateDebugResValues\",\":app:generateDebugResources\",\":app:packageDebugResources\",\":app:processDebugNavigationResources\",\":app:mergeDebugResources\",\":app:generateDebugBuildConfig\",\":app:parseDebugLocalResources\",\":app:checkDebugAarMetadata\",\":app:dataBindingGenBaseClassesDebug\",\":app:compileDebugNavigationResources\",\":app:mapDebugSourceSetPaths\",\":app:createDebugCompatibleScreenManifests\",\":app:extractDeepLinksDebug\",\":app:processDebugMainManifest\",\":app:processDebugManifest\",\":app:preDebugUnitTestBuild\",\":app:javaPreCompileDebug\",\":app:processDebugManifestForPackage\",\":app:javaPreCompileDebugUnitTest\",\":app:processDebugResources\",\":app:compileDebugKotlin\",\":app:compileDebugJavaWithJavac\",\":app:processDebugJavaRes\",\":app:bundleDebugClassesToCompileJar\",\":app:bundleDebugClassesToRuntimeJar\",\":app:compileDebugUnitTestKotlin\",\":app:compileDebugUnitTestJavaWithJavac\",\":app:processDebugUnitTestJavaRes\",\":app:testDebugUnitTest\"]\ngradle.taskGraph.whenReady { graph ->\n    def names = graph.allTasks.collect { it.path }\n    if (gradle.startParameter.taskNames != [\":app:testDebugUnitTest\",\"--tests\",\"com.silentexec.android.voice.VoicePrimaryActionFenceTest\",\"--tests\",\"com.silentexec.android.voice.VoicePrimaryActionSourceContractTest\",\"--tests\",\"com.silentexec.android.ui.VoiceDraftOwnershipTest\",\"--tests\",\"com.silentexec.android.MicrophonePermissionSourceContractTest\",\"--tests\",\"com.silentexec.android.VoiceCaptureFenceTest\",\"--tests\",\"com.silentexec.android.voice.LocalPlaybackSessionTest\",\"--tests\",\"com.silentexec.android.voice.VoiceCapabilityDiagnosticsTest\",\"--tests\",\"com.silentexec.android.V590VoiceAndUiTest\"] ||\n        names.size() != expected.size() || names.toSet() != expected.toSet()) {\n        def requestedExact = gradle.startParameter.taskNames == [\":app:testDebugUnitTest\",\"--tests\",\"com.silentexec.android.voice.VoicePrimaryActionFenceTest\",\"--tests\",\"com.silentexec.android.voice.VoicePrimaryActionSourceContractTest\",\"--tests\",\"com.silentexec.android.ui.VoiceDraftOwnershipTest\",\"--tests\",\"com.silentexec.android.MicrophonePermissionSourceContractTest\",\"--tests\",\"com.silentexec.android.VoiceCaptureFenceTest\",\"--tests\",\"com.silentexec.android.voice.LocalPlaybackSessionTest\",\"--tests\",\"com.silentexec.android.voice.VoiceCapabilityDiagnosticsTest\",\"--tests\",\"com.silentexec.android.V590VoiceAndUiTest\"]\n        def bounded = names.size() <= 256\n        println(\"VOICE_PRIMARY_GRAPH_HELD requested_exact=\" + (requestedExact ? \"1\" : \"0\") + \" bounded=\" + (bounded ? \"1\" : \"0\"))\n        if (bounded) {\n            def seen = names.toSet()\n            def missing = (0..<expected.size()).findAll { i -> !seen.contains(expected[i]) }\n            def unexpected = seen - expected.toSet()\n            println(\"VOICE_PRIMARY_GRAPH_COUNTS total=\" + names.size() + \" unique=\" + seen.size() + \" missing=\" + missing.size() + \" unknown=\" + unexpected.size())\n            println(\"VOICE_PRIMARY_GRAPH_MISSING_INDICES \" + (missing.isEmpty() ? \"NONE\" : missing.join(\",\")))\n        }\n        throw new GradleException(\"VOICE_PRIMARY_TASK_GRAPH_HOLD\")\n    }\n    println(\"VOICE_PRIMARY_PURE_TASK_GRAPH_PASS tasks=34\")\n}\n","graph_digest":{"bytes":3388,"git":"d02a4facb8d640759192d568e10119ce7f3dfd8b","sha256":"1b2e0729d3f921f5a8aaa954c20b246efa00b0e1a2f02a7a34d00ec36176b8ba"}}''')
BASE = SPEC["base"]
PRIMARY = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
HEAD = os.environ["GITHUB_SHA"]
PAYLOADS = SPEC["payloads"]
PINS = SPEC["pins"]
CARRIERS = {v["carrier"]: v["carrier_digest"] for v in PAYLOADS.values()}
EXPECTED = SPEC["expected"]


def need(ok, category):
    if not ok:
        raise RuntimeError("VOICE_PRIMARY_" + category + "_HOLD")


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()


def ident(s):
    return (s.st_dev, s.st_ino, s.st_uid, s.st_mode, s.st_nlink,
            s.st_size, s.st_mtime_ns, s.st_ctime_ns)


def valid_file(s, cap):
    return (stat.S_ISREG(s.st_mode) and s.st_uid == os.getuid() and
            s.st_nlink == 1 and 0 < s.st_size <= cap)


def digest(raw):
    return {"bytes": len(raw), "git": hashlib.sha1(
        b"blob " + str(len(raw)).encode("ascii") + b"\x00" + raw
    ).hexdigest(), "sha256": hashlib.sha256(raw).hexdigest()}


def read_regular(path, cap=1_048_576):
    before = path.lstat()
    need(path.is_absolute() and path.resolve(strict=True) == path and valid_file(before, cap), "FILE_ID")
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    with os.fdopen(fd, "rb") as stream:
        opened = os.fstat(stream.fileno())
        need(ident(before) == ident(opened), "FILE_OPEN")
        raw = stream.read(cap + 1)
        after = os.fstat(stream.fileno())
        need(len(raw) == before.st_size and 0 < len(raw) <= cap and
             ident(before) == ident(after) == ident(path.lstat()) and
             path.resolve(strict=True) == path, "FILE_READ")
    return raw


def read_expected(path, expected):
    raw = read_regular(path, expected["bytes"])
    need(digest(raw) == expected, "FILE_DIGEST")
    return raw


def verify_common(root):
    need(git(root, "rev-parse", "HEAD") == HEAD and
         git(root, "rev-parse", "--show-toplevel") == str(root), "CHECKOUT")
    need(git(root, "rev-list", "--parents", "-n", "1", HEAD) == f"{HEAD} {BASE}", "PARENT")
    delta = {p: "A" for p in CARRIERS}
    delta[SPEC["harness"]] = "A"
    delta[SPEC["workflow"]] = "A"
    need(len(delta) == 14 and len(CARRIERS) == 12 and len(PINS) == 28 and len(PAYLOADS) == 12, "SPEC")
    need(sorted(git(root, "diff", "--name-status", "--no-renames", BASE, HEAD).splitlines()) ==
         sorted(f"{status}\t{p}" for p, status in delta.items()), "DELTA")
    for p in delta:
        need(not git(root, "ls-tree", BASE, "--", p), "BASE_ABSENCE")
    for p, oid in PINS.items():
        need(git(root, "rev-parse", BASE + ":" + p) == oid and
             git(root, "rev-parse", HEAD + ":" + p) == oid, "PIN")
    for p, d in CARRIERS.items():
        need(git(root, "rev-parse", HEAD + ":" + p) == d["git"], "CARRIER_COMMIT")
        read_expected(root / p, d)
    for p in (SPEC["harness"], SPEC["workflow"]):
        need(digest(read_regular(root / p))["git"] == git(root, "rev-parse", HEAD + ":" + p), "HARNESS")
    for p, row in PAYLOADS.items():
        if row["status"] == "A":
            need(row["pre"] is None and not git(root, "ls-tree", BASE, "--", p) and
                 not git(root, "ls-tree", HEAD, "--", p), "TARGET_ABSENCE")
        else:
            need(row["status"] == "M" and row["pre"]["git"] == PINS[p], "TARGET_PREIMAGE")


def verify_primary():
    need(Path.cwd().resolve(strict=True) == PRIMARY, "PRIMARY_CWD")
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    branch = SPEC["branch"]
    need(event.get("before") == "0" * 40 and event.get("after") == HEAD and
         event.get("created") is True and event.get("deleted") is False and event.get("ref") == branch and
         event.get("sender", {}).get("login") == "tahadeab-ai" and
         event.get("sender", {}).get("id") == 298242713, "OWNER_EVENT")
    need(os.environ["GITHUB_REF"] == branch and os.environ["GITHUB_REPOSITORY"] == SPEC["repo"] and
         os.environ["GITHUB_EVENT_NAME"] == "push" and os.environ["GITHUB_RUN_ATTEMPT"] == "1" and
         os.environ["GITHUB_WORKFLOW_SHA"] == HEAD and
         os.environ["GITHUB_WORKFLOW_REF"] == SPEC["repo"] + "/" + SPEC["workflow"] + "@" + branch, "WORKFLOW_EVENT")
    verify_common(PRIMARY)
    for p, oid in PINS.items():
        need(digest(read_regular(PRIMARY / p))["git"] == oid, "PRIMARY_PHYSICAL_PIN")
    for p, row in PAYLOADS.items():
        if row["status"] == "M":
            read_expected(PRIMARY / p, row["pre"])
        else:
            need(not (PRIMARY / p).exists() and not (PRIMARY / p).is_symlink(), "PRIMARY_NEW_ABSENCE")
    need(not git(PRIMARY, "status", "--porcelain", "--untracked-files=all", "--ignored=matching"), "PRIMARY_DIRTY")
    print("VOICE_PRIMARY_PRIMARY_SOURCE_PASS delta=14 pins=28")


def owned_stage():
    root = Path(os.environ["VOICE_PRIMARY_STAGE_ROOT"])
    temp = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    s = root.lstat()
    need(root.is_absolute() and root.parent == temp and root.resolve(strict=True) == root and
         root.name.startswith("voice-primary-actions.") and stat.S_ISDIR(s.st_mode) and
         s.st_uid == os.getuid() and stat.S_IMODE(s.st_mode) == 0o700, "ROOT")
    stage = root / "stage"
    st = stage.lstat()
    need(stage.resolve(strict=True) == stage and stat.S_ISDIR(st.st_mode) and st.st_uid == os.getuid(), "STAGE")
    for name in ("gradle-home", "project-cache", "kotlin-cache", "java-tmp"):
        p = root / name
        ps = p.lstat()
        need(p.resolve(strict=True) == p and stat.S_ISDIR(ps.st_mode) and ps.st_uid == os.getuid() and
             stat.S_IMODE(ps.st_mode) == 0o700, "CACHE")
    return root, stage


def no_native(stage):
    for p in (stage / "android-agent/.gradle", stage / "android-agent/.kotlin",
              stage / "android-agent/app/.cxx", stage / "android-agent/app/build/outputs/apk"):
        need(not p.exists() and not p.is_symlink(), "NATIVE_OR_LOCAL_CACHE")
    for path in (stage / "android-agent/app/build", stage / "android-agent/build"):
        if path.exists() or path.is_symlink():
            need(path.resolve(strict=True) == path and stat.S_ISDIR(path.lstat().st_mode), "BUILD_ROOT")
            need(not any(p.suffix == ".apk" or p.name == "libllama_jni.so" for p in path.rglob("*")), "BUILD_OUTPUT")


def verify_stage(staged, before_build=False):
    root, stage = owned_stage()
    verify_common(stage)
    need(not git(stage, "diff", "--cached", "--name-status"), "STAGED_INDEX")
    expected_dirty = set()
    for p, oid in PINS.items():
        if staged and p in PAYLOADS:
            read_expected(stage / p, PAYLOADS[p]["post"])
        else:
            need(digest(read_regular(stage / p))["git"] == oid, "STAGE_PHYSICAL_PIN")
    for p, row in PAYLOADS.items():
        target = stage / p
        if staged:
            read_expected(target, row["post"])
            expected_dirty.add((" M " if row["status"] == "M" else "?? ") + p)
        elif row["status"] == "A":
            need(not target.exists() and not target.is_symlink(), "STAGE_ABSENCE")
        else:
            read_expected(target, row["pre"])
    dirty = set(subprocess.check_output(["git", "-C", str(stage), "status", "--porcelain", "--untracked-files=all", "--ignored=matching"], text=True).splitlines())
    diff = set(git(stage, "diff", "--name-status", "--no-renames").splitlines())
    if staged:
        expected_m = {"M\t" + p for p, row in PAYLOADS.items() if row["status"] == "M"}
        need(len(expected_m) == 9 and len(expected_dirty) == 12 and diff == expected_m, "STAGE_DELTA")
        need(expected_dirty <= dirty and dirty - expected_dirty <= {"!! android-agent/app/build/", "!! android-agent/build/"}, "STAGE_DIRTY")
        if before_build:
            need(dirty == expected_dirty, "STAGE_PREBUILD_DIRTY")
        read_expected(root / "test-graph.gradle", SPEC["graph_digest"])
    else:
        need(not dirty and not diff, "STAGE_PRISTINE")
    no_native(stage)
    return root, stage


def write_exact(target, prior, raw, post):
    need(target.parent.resolve(strict=True) == target.parent and
         stat.S_ISDIR(target.parent.lstat().st_mode) and target.parent.lstat().st_uid == os.getuid(), "TARGET_PARENT")
    need(digest(raw) == post, "POSTIMAGE")
    if prior is None:
        need(not target.exists() and not target.is_symlink(), "NEW_TARGET")
        fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600)
        with os.fdopen(fd, "wb") as stream:
            s = os.fstat(stream.fileno())
            need(stat.S_ISREG(s.st_mode) and s.st_uid == os.getuid() and s.st_nlink == 1, "NEW_FILE")
            stream.write(raw)
    else:
        old = target.lstat()
        need(target.resolve(strict=True) == target and valid_file(old, prior["bytes"]), "MODIFIED_TARGET")
        fd = os.open(target, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
        with os.fdopen(fd, "r+b") as stream:
            opened = os.fstat(stream.fileno())
            need(ident(old) == ident(opened), "MODIFIED_OPEN")
            existing = stream.read(prior["bytes"] + 1)
            need(digest(existing) == prior and ident(old) == ident(os.fstat(stream.fileno())) == ident(target.lstat()), "MODIFIED_PREIMAGE")
            stream.seek(0)
            stream.truncate(0)
            stream.write(raw)
    read_expected(target, post)


def materialize():
    verify_primary()
    root, stage = verify_stage(False)
    for path, row in PAYLOADS.items():
        target = stage / path
        source = read_expected(stage / row["carrier"], row["carrier_digest"])
        if row["encoding"] == "literal":
            patch = json.loads(source.decode("utf-8", "strict"))
            need(set(patch) == {"format", "path", "preGit", "postGit", "replacements"} and
                 patch["format"] == "exact sequential literal replacements" and patch["path"] == path and
                 patch["preGit"] == row["pre"]["git"] and patch["postGit"] == row["post"]["git"] and
                 len(patch["replacements"]) == 7, "LITERAL_SPEC")
            text = read_expected(target, row["pre"]).decode("utf-8", "strict")
            for edit in patch["replacements"]:
                need(set(edit) == {"before", "after"} and type(edit["before"]) is str and
                     type(edit["after"]) is str and edit["before"] and text.count(edit["before"]) == 1, "LITERAL_APPLY")
                text = text.replace(edit["before"], edit["after"], 1)
            source = text.encode("utf-8", "strict")
        else:
            need(row["encoding"] == "raw", "ENCODING")
        write_exact(target, row["pre"], source, row["post"])
    write_exact(root / "test-graph.gradle", None, SPEC["graph"].encode("utf-8"), SPEC["graph_digest"])
    verify_stage(True, before_build=True)
    print("VOICE_PRIMARY_STAGED_SOURCE_PASS modified=9 additions=3 instrumentation_source_only=1")


def predispatch():
    verify_primary()
    root, stage = verify_stage(True, before_build=True)
    report = stage / "android-agent/app/build/test-results/testDebugUnitTest"
    need(not report.exists() and not report.is_symlink(), "PREEXISTING_REPORT")
    read_expected(root / "test-graph.gradle", SPEC["graph_digest"])
    print("VOICE_PRIMARY_PREDISPATCH_GRAPH_PASS")


def results():
    _, stage = owned_stage()
    directory = stage / "android-agent/app/build/test-results/testDebugUnitTest"
    need(directory.resolve(strict=True) == directory and stat.S_ISDIR(directory.lstat().st_mode), "XML_ROOT")
    need(len(EXPECTED) == 8 and sum(len(v) for v in EXPECTED.values()) == 51, "TEST_SPEC")
    paths = {directory / ("TEST-" + cls + ".xml") for cls in EXPECTED}
    need(set(directory.glob("TEST-*.xml")) == paths, "XML_SUITE_SET")
    for cls, names in EXPECTED.items():
        raw = read_regular(directory / ("TEST-" + cls + ".xml"), 65536)
        need(b"<!DOCTYPE" not in raw and b"<!ENTITY" not in raw, "XML_ENTITY")
        suite = ET.fromstring(raw)
        need(suite.tag == "testsuite" and suite.attrib.get("name") == cls and
             suite.attrib.get("tests") == str(len(names)) and
             all(suite.attrib.get(k) == "0" for k in ("failures", "errors", "skipped")), "XML_COUNTS")
        cases = suite.findall("testcase")
        need(len(cases) == len(list(suite.iter("testcase"))) == len(names) == len(set(names)) and
             not any(node.tag in {"failure", "error", "skipped"} for node in suite.iter()) and
             sorted(c.attrib["name"] for c in cases) == sorted(names) and
             all(c.attrib.get("classname") == cls and len(c) == 0 for c in cases), "XML_IDENTITIES")
        for name in names:
            print("VOICE_PRIMARY_JVM_TEST_PASS " + cls + "." + name)
    no_native(stage)
    print("VOICE_PRIMARY_ACTUAL_JVM_PASS tests=51 classes=8 instrumentation_compiled=0")


def final():
    verify_primary()
    verify_stage(True)
    print("VOICE_PRIMARY_FINAL_SOURCE_PASS")


if __name__ == "__main__":
    need(len(sys.argv) == 2 and sys.argv[1] in {"initial", "stage", "pre", "results", "final"}, "MODE")
    modes = {"initial": verify_primary, "stage": materialize, "pre": predispatch,
             "results": results, "final": final}
    modes[sys.argv[1]]()
