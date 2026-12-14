package com.silentexec.android

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ModelCardState
import com.silentexec.android.ui.screens.EdgeModelCard
import com.silentexec.android.ui.theme.SilentExecTheme
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRemovalUiTest {
    @Test
    fun modelRemovalRequiresExplicitConfirmationInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val arabic = mutableStateOf(false)
        val callbacks = AtomicInteger(0)
        val name = "synthetic-fixture.gguf"
        val fixture = ModelCardState(
            release = ModelReleaseItem("synthetic", name, 4096, "https://example.invalid/model", null),
            isDownloaded = true,
            isActive = false
        )
        fun find(label: String): AccessibilityNodeInfo? {
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            inst.uiAutomation.rootInActiveWindow?.let(nodes::add)
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.packageName?.toString() == context.packageName && node.isVisibleToUser &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)) return node
                for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
            }
            return null
        }
        fun waitFor(label: String): AccessibilityNodeInfo {
            val until = SystemClock.uptimeMillis() + 7_000
            while (SystemClock.uptimeMillis() < until) {
                find(label)?.let { return it }
                SystemClock.sleep(120)
            }
            error("Fixture visibility not reached: $label")
        }
        fun click(label: String) {
            val control = generateSequence(waitFor(label)) { it.parent }
                .firstOrNull { it.isClickable && it.isEnabled } ?: error("No clickable control for $label")
            assertTrue(control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            inst.runOnMainSync {
                activity.setContent {
                    SilentExecTheme(ThemeMode.DARK, arabic.value) {
                        EdgeModelCard(fixture, "", arabic.value, {}, {}, {}, {}, {}, { callbacks.incrementAndGet() })
                    }
                }
            }
            for (ar in listOf(false, true)) {
                inst.runOnMainSync { arabic.value = ar }
                val delete = if (ar) "حذف النموذج: $name" else "Delete model: $name"
                val title = if (ar) "حذف النموذج من الجهاز؟" else "Remove model from this device?"
                val before = callbacks.get()
                click(delete)
                waitFor(title)
                assertEquals("Opening the dialog must not call removal", before, callbacks.get())
                click(if (ar) "إلغاء" else "Cancel")
                waitFor(delete)
                assertEquals("Cancel must not call removal", before, callbacks.get())
                click(delete)
                waitFor(title)
                click(if (ar) "حذف النموذج" else "Remove model")
                waitFor(delete)
                assertEquals("Only explicit confirmation calls removal", before + 1, callbacks.get())
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }
}
