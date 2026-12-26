package com.silentexec.android

import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import android.graphics.Rect
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Fresh, offline disposable API34 emulator; only synthetic history files. */
class HistoryRecoveryFixtureTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context = ins.targetContext
    private val historyFile get() = File(context.filesDir, "chat_sessions.json")
    private val recoveryRoot get() = File(context.noBackupFilesDir, "chat_history_recovery")

    private fun vm(activity: MainActivity) = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
    private fun initialize(language: String = "en") {
        assertEquals("com.silentexec.android.debug", context.packageName)
        AppSettings(context).language = language
        AppSettings(context).onboardingReadinessShown = true
    }
    private fun launch() {
        ins.startActivitySync(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }
    private fun awaitActivity(excluded: MainActivity? = null,
                              ready: (ChatUiState) -> Boolean): MainActivity {
        val deadline = SystemClock.uptimeMillis() + 40_000
        while (SystemClock.uptimeMillis() < deadline) {
            var found: MainActivity? = null
            ins.runOnMainSync {
                found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it !== excluded && ready(vm(it).chatState) }
            }
            if (found != null) return found!!
            SystemClock.sleep(100)
        }
        error("Expected history state unavailable")
    }
    private fun clickText(label: String) {
        val deadline = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = ins.uiAutomation.rootInActiveWindow
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            root?.let(nodes::add)
            while (nodes.isNotEmpty()) {
                val node = nodes.removeFirst()
                if (node.packageName?.toString() == context.packageName &&
                    (node.text?.toString()?.equals(label, ignoreCase = true) == true ||
                        node.contentDescription?.toString()?.equals(label, ignoreCase = true) == true)) {
                    val target = generateSequence(node) { it.parent }.firstOrNull {
                        it.packageName?.toString() == context.packageName && it.isClickable &&
                            it.isEnabled && it.isVisibleToUser
                    }
                    if (target != null) {
                        val bounds = Rect()
                        target.getBoundsInScreen(bounds)
                        if (!bounds.isEmpty) {
                            val down = SystemClock.uptimeMillis()
                            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                                try {
                                    assertTrue("Touch input was not delivered", ins.uiAutomation.injectInputEvent(event, true))
                                } finally {
                                    event.recycle()
                                }
                            }
                            return
                        }
                    }
                }
                for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
            }
            SystemClock.sleep(100)
        }
        error("Missing actual recovery control: $label")
    }
    private fun originals(): Map<String, ByteArray> = linkedMapOf(
        "chat_sessions.json" to byteArrayOf(0xff.toByte(), 5, 6),
        "chat_sessions.json.bak" to "{synthetic broken backup".toByteArray(),
        "chat_sessions.json.new" to byteArrayOf(7, 8, 9)
    )
    private fun assertPreserved() {
        val dir = requireNotNull(recoveryRoot.listFiles()).single()
        assertEquals(originals().keys, requireNotNull(dir.listFiles()).map { it.name }.toSet())
        originals().forEach { (name, bytes) -> assertArrayEquals(bytes, File(dir, name).readBytes()) }
    }

    @Test fun actualArabicCancelAndRetryLoadPreviouslyUnreadableHistoryWithoutReset() {
        initialize("ar")
        historyFile.writeText("{fixture broken")
        launch()
        val activity = awaitActivity { it.historyRecoveryAvailable }
        ins.runOnMainSync { assertTrue(vm(activity).chatState.acceptComposerText("retry draft")) }
        clickText("حفظ السجل وبدء جديد")
        clickText("إلغاء")
        assertEquals("{fixture broken", historyFile.readText())
        assertFalse(recoveryRoot.exists())
        // Synthetic external repair simulates a transient storage failure.
        val existing = ChatSession(id = "retry-fixture", title = "Existing", messages =
            listOf(ChatMessage(role = ChatRole.USER, content = "existing synthetic chat")))
        ChatHistoryStore.saveSessions(context, listOf(existing))
        clickText("إعادة محاولة تحميل السجل")
        val restored = awaitActivity { it.historyLoaded }
        ins.runOnMainSync {
            val state = vm(restored).chatState
            assertEquals(listOf(existing), state.sessions.toList())
            assertEquals("retry draft", state.composerText)
            assertFalse(state.historyRecoveredFresh)
            restored.finish()
        }
        assertFalse(recoveryRoot.exists())
    }

    @Test fun actualCancelThenConfirmPreservesAllBytesAcrossActivityRecreation() {
        initialize()
        originals().forEach { (name, bytes) -> File(context.filesDir, name).writeBytes(bytes) }
        launch()
        val original = awaitActivity { it.historyRecoveryAvailable }
        ins.runOnMainSync { assertTrue(vm(original).chatState.acceptComposerText("preserve this draft")) }
        clickText("Start fresh, preserve history")
        clickText("Cancel")
        originals().forEach { (name, bytes) -> assertArrayEquals(bytes, File(context.filesDir, name).readBytes()) }
        assertFalse(recoveryRoot.exists())

        // Queue a barrier before actual confirmation; pending state must survive recreation.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val barrier = ChatHistoryStore.saver(context).readAfterWrites {
            entered.countDown()
            check(release.await(45, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            clickText("Start fresh, preserve history")
            clickText("Preserve and start fresh")
            val pending = awaitActivity { it.historyRecoveryPending }
            ins.runOnMainSync {
                assertEquals("preserve this draft", vm(pending).chatState.composerText)
                assertFalse(vm(pending).chatState.historyLoaded)
                pending.recreate()
            }
            val recreated = awaitActivity(pending) { it.historyRecoveryPending }
            ins.runOnMainSync {
                assertFalse(vm(recreated).chatState.historyLoaded)
                assertEquals("preserve this draft", vm(recreated).chatState.composerText)
            }
            originals().forEach { (name, bytes) -> assertArrayEquals(bytes, File(context.filesDir, name).readBytes()) }
            release.countDown()
            barrier.get(5, TimeUnit.SECONDS)
            val recovered = awaitActivity { it.historyLoaded && it.historyRecoveredFresh }
            assertSame(recreated, recovered)
            assertPreserved()
            assertTrue(ChatHistoryStore.loadSessions(context).isEmpty())
            assertEquals("[]", historyFile.readText())
            ins.runOnMainSync {
                val state = vm(recovered).chatState
                assertEquals("preserve this draft", state.composerText)
                assertTrue(state.messages.isEmpty())
                state.messages.add(ChatMessage(role = ChatRole.USER, content = "new synthetic conversation"))
                MainActivity::class.java.getDeclaredMethod("persistCurrentChatSession")
                    .apply { isAccessible = true }.invoke(recovered)
                recovered.finish()
            }
            val saved = ChatHistoryStore.loadSessions(context)
            assertEquals("new synthetic conversation", saved.single().messages.single().content)
            assertPreserved()
        } finally {
            release.countDown()
        }
    }

    // Workflow force-stops the process between this method and confirmed recovery.
    @Test fun actualRelaunchAfterForcedProcessStopRetainsPrivateCopyAndNewHistory() {
        initialize()
        assertPreserved()
        assertEquals("new synthetic conversation", ChatHistoryStore.loadSessions(context).single().messages.single().content)
        launch()
        val activity = awaitActivity { it.historyLoaded }
        ins.runOnMainSync {
            val state = vm(activity).chatState
            assertTrue(state.messages.isEmpty())
            assertEquals("new synthetic conversation", state.sessions.single().messages.single().content)
            assertFalse(state.historyRecoveryAvailable)
            activity.finish()
        }
        assertPreserved()
    }
}
