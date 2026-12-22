package com.silentexec.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

class OfflineVoiceUnavailableUiTest {
    @Test
    fun unavailableLocalSpeechPreservesEditableDraftInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        // API 30 cannot use Android's on-device recognizer factory. The test
        // grants only the disposable fixture permission; it never records audio.
        check(Build.VERSION.SDK_INT == 30)
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED)

        fun await(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                inst.uiAutomation.rootInActiveWindow?.let(nodes::add)
                inst.uiAutomation.windows.mapNotNull { it.root }.forEach(nodes::add)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.packageName?.toString() == context.packageName &&
                        node.isVisibleToUser && predicate(node)) return node
                    for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
                }
                SystemClock.sleep(120)
            }
            error("Missing expected voice UI: $label")
        }

        fun text(label: String) = await(label) {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }

        fun click(label: String) {
            val named = await(label) {
                (it.text?.toString() == label || it.contentDescription?.toString() == label) &&
                generateSequence(it) { n -> n.parent }.any { n ->
                    n.isClickable && n.isEnabled && n.isVisibleToUser &&
                    n.packageName?.toString() == context.packageName
                }
            }
            val action = generateSequence(named) { it.parent }.first {
                it.isClickable && it.isEnabled && it.isVisibleToUser &&
                    it.packageName?.toString() == context.packageName
            }
            check(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }

        val settings = AppSettings(context)
        val previousLanguage = settings.language
        try {
            for (arabic in listOf(false, true)) {
                val language = if (arabic) "ar" else "en"
                inst.runOnMainSync { settings.setLanguageAndApply(language) }
                val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                try {
                    lateinit var vm: SilentExecSessionViewModel
                    var originalMessages = emptyList<String>()
                    val draft = if (arabic) "مسودة اختبار الصوت" else "Offline voice draft fixture"
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.activeTab = AgentTab.CHAT
                        check(vm.uiState.isArabic == arabic)
                        vm.chatState.isAgentMode = false
                        vm.chatState.composerText = draft
                        originalMessages = vm.chatState.messages.map { it.id }
                    }
                    await("editable draft") { it.isEditable && it.text?.toString() == draft }
                    click(if (arabic) "إدخال صوتي" else "Voice input")
                    text(if (arabic) "التعرف الصوتي المحلي غير متاح. استخدم الكتابة أو فعّل محركًا محليًا متوافقًا."
                        else "On-device speech recognition is unavailable. Type or enable a compatible local recognizer.")
                    text(if (arabic) "ابدأ التحدث" else "Start speaking")
                    click(if (arabic) "إغلاق" else "Close")
                    await("preserved editable draft") { it.isEditable && it.text?.toString() == draft }
                    inst.runOnMainSync {
                        check(vm.chatState.composerText == draft)
                        check(vm.chatState.messages.map { it.id } == originalMessages)
                        check(!vm.uiState.isRunning && vm.activeEngine == null)
                        check(!vm.chatState.isStreaming && !vm.chatState.isModelLoading)
                    }
                    Log.i("OfflineVoiceQA", "language=$language unavailable_local_speech_editable_draft_no_execution")
                } finally {
                    inst.runOnMainSync { activity.finish() }
                }
            }
        } finally {
            inst.runOnMainSync { settings.setLanguageAndApply(previousLanguage) }
        }
    }
}
