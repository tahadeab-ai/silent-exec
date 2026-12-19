package com.silentexec.android

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityService
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSystemDocumentPickerTest {
    @Test
    fun systemPickerImportsOnlySelectedSyntheticDocumentAndKeepsDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug" && Build.VERSION.SDK_INT >= 29)
        check(InstrumentationRegistry.getArguments().getString("runSystemDocumentPicker") == "true")
        val fileName = "silentexec-picker-fixture-702.txt"
        val text = "Synthetic local document content 702"
        val draft = "Unsent fixture draft"
        val resolver = context.contentResolver
        val settings = AppSettings(context)
        val priorSource = settings.inferenceSource
        val fixture = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        var activity: MainActivity? = null
        try {
            requireNotNull(resolver.openOutputStream(fixture)).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            assertEquals(1, resolver.update(fixture, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            settings.inferenceSource = InferenceSource.OFFLINE
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = launched
            lateinit var vm: SilentExecSessionViewModel
            var originalMessageCount = 0
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.inferenceSource = InferenceSource.OFFLINE
                vm.chatState.isAgentMode = false
                vm.chatState.composerText = draft
                vm.chatState.pendingAttachments.clear()
                originalMessageCount = vm.chatState.messages.size
            }

            fun openPicker() {
                tap(inst, requireNode(inst, context.packageName, "Attach file or image"))
                tap(inst, requireNode(inst, context.packageName, "Attach Document (PDF / Text / Code)"))
                await("Android DocumentsUI did not open") {
                    inst.uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith(".documentsui") == true
                }
            }

            openPicker()
            assertTrue(inst.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            await("Composer did not return after cancellation") { find(inst, context.packageName, draft) != null }
            inst.runOnMainSync {
                assertTrue(vm.chatState.pendingAttachments.isEmpty())
                assertEquals(draft, vm.chatState.composerText)
                assertEquals(originalMessageCount, vm.chatState.messages.size)
            }

            openPicker()
            val chooser = requireNotNull(inst.uiAutomation.rootInActiveWindow?.packageName?.toString())
            if (find(inst, chooser, fileName) == null) {
                val roots = listOf("Show roots", "Open navigation drawer").firstNotNullOfOrNull {
                    find(inst, chooser, it)
                } ?: error("DocumentsUI roots control not found")
                tap(inst, roots)
                tap(inst, requireNode(inst, chooser, "Downloads"))
            }
            // Use the picker row's own click action rather than tapping its center,
            // which can land on a child control or an overlay in the system UI.
            val document = requireNode(inst, chooser, fileName)
            val row = generateSequence(document) { it.parent }.firstOrNull {
                it.packageName?.toString() == chooser && it.isVisibleToUser && it.isEnabled &&
                    it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
            } ?: error("Synthetic document has no enabled picker click action")
            assertTrue("DocumentsUI rejected the synthetic file click",
                row.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("DocumentsUI did not return to SilentExec after the fixture was tapped") {
                inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
            }
            await("Picker returned, but SilentExec did not extract exactly one document") {
                var count = 0
                inst.runOnMainSync { count = vm.chatState.pendingAttachments.size }
                count == 1
            }
            // The chip text includes an icon and extraction summary; its remove action
            // carries the exact user-visible accessibility label for this filename.
            requireNode(inst, context.packageName, "Remove $fileName")
            inst.runOnMainSync {
                val attached = vm.chatState.pendingAttachments.single()
                assertEquals(fileName, attached.displayName)
                assertEquals(AttachmentKind.DOCUMENT, attached.kind)
                assertEquals(text, attached.extractedText?.trim())
                assertEquals(draft, vm.chatState.composerText)
                assertEquals(originalMessageCount, vm.chatState.messages.size)
                assertTrue(!vm.chatState.isStreaming)
            }
            android.util.Log.i("SystemDocumentPicker", "SILENTEXEC_SYSTEM_DOCUMENT_PICKER verified")
        } finally {
            inst.runOnMainSync { activity?.finish() }
            resolver.delete(fixture, null, null)
            settings.inferenceSource = priorSource
        }
    }

    private fun find(inst: Instrumentation, owner: String, label: String): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        inst.uiAutomation.rootInActiveWindow?.let(queue::add)
        inst.uiAutomation.windows.mapNotNull { it.root }.forEach(queue::add)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == owner && node.isVisibleToUser &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return null
    }

    private fun requireNode(inst: Instrumentation, owner: String, label: String): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        await("Could not find $label in $owner") {
            node = find(inst, owner, label)
            node != null
        }
        return requireNotNull(node)
    }

    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(120)
        }
        error(message)
    }

    private fun tap(inst: Instrumentation, node: AccessibilityNodeInfo) {
        val action = generateSequence(node) { it.parent }.firstOrNull {
            it.packageName == node.packageName && it.isClickable && it.isVisibleToUser && it.isEnabled
        } ?: node
        val bounds = Rect().also(action::getBoundsInScreen)
        check(!bounds.isEmpty) { "Picker control has empty bounds" }
        val now = SystemClock.uptimeMillis()
        for (type in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), type,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                check(inst.uiAutomation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
    }
}
