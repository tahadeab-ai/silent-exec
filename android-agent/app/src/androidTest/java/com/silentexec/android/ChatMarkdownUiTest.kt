package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

class ChatMarkdownUiTest {
    @Test
    fun rendersFixtureTableAndBilingualCodeCopyControl() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
            fun show(markdown: String, arabic: Boolean) {
                inst.runOnMainSync {
                    vm.uiState.showPermissionsHub = false
                    vm.uiState.activeTab = AgentTab.CHAT
                    vm.uiState.isArabic = arabic
                    vm.uiState.traceItems.clear()
                    vm.chatState.isAgentMode = false
                    vm.chatState.messages.clear()
                    vm.chatState.messages.add(ChatMessage(role = ChatRole.ASSISTANT, content = markdown))
                }
            }
            show("| State | Item |\n| --- | --- |\n| READY-37 | Sample |", arabic = false)
            awaitText(inst, context.packageName, "READY-37")
            val fence = "~~~".replace('~', 96.toChar())
            val code = fence + "kotlin\nval marker = 742\n" + fence
            show(code, arabic = false)
            awaitText(inst, context.packageName, "val marker = 742")
            awaitText(inst, context.packageName, "Copy code")
            show(code, arabic = true)
            awaitText(inst, context.packageName, "نسخ الكود")
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    private fun awaitText(inst: Instrumentation, packageName: String, expected: String) {
        val ui = inst.uiAutomation
        val until = SystemClock.uptimeMillis() + 12_000L
        var activePackage = "<no active window>"
        var matchingNode = false
        var inAppNodes = 0
        inst.waitForIdleSync()
        while (SystemClock.uptimeMillis() < until) {
            val root = ui.rootInActiveWindow
            if (root != null) {
                activePackage = root.packageName?.toString() ?: "<unknown>"
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                var observed = 0
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.packageName?.toString() == packageName) {
                        observed++
                        val matches = node.text?.toString()?.contains(expected) == true ||
                            node.contentDescription?.toString()?.contains(expected) == true
                        if (matches) {
                            matchingNode = true
                            if (node.isVisibleToUser) return
                        }
                    }
                    for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
                }
                inAppNodes = maxOf(inAppNodes, observed)
            }
            SystemClock.sleep(180)
        }
        throw AssertionError("Fixture not visible: $expected (package=$activePackage, nodes=$inAppNodes, match=$matchingNode)")
    }
}
