package com.silentexec.android

import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.HistoryHydrationFixtureGate
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Test

class HistoryHydrationRaceFixtureTest {
    @Test
    fun preHydrationSendAndClearCannotLoseHistoryAcrossFinishOrRecreate() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        AppSettings(context).onboardingReadinessShown = true
        val old = listOf(ChatSession(id = "history-race-fixture", title = "Synthetic history",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Already saved"))))
        ChatHistoryStore.saveSessions(context, old)
        fun vm(a: MainActivity) = ViewModelProvider(a)[SilentExecSessionViewModel::class.java]
        fun arm() {
            HistoryHydrationFixtureGate.entrants.set(0)
            HistoryHydrationFixtureGate.release = CountDownLatch(1)
        }
        fun release() {
            HistoryHydrationFixtureGate.release?.countDown()
            HistoryHydrationFixtureGate.release = null
        }
        fun await(description: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error("Timed out: $description")
        }
        fun launch() = ins.startActivitySync(Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val send = MainActivity::class.java.getDeclaredMethod("sendChatMessage", String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val clear = MainActivity::class.java.getDeclaredMethod("clearChatSessions").apply { isAccessible = true }
        val select = MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java).apply { isAccessible = true }
        val newChat = MainActivity::class.java.getDeclaredMethod("newChatSession").apply { isAccessible = true }
        fun blocked(a: MainActivity, draft: String, expectExistingDraft: Boolean = false) {
            ins.runOnMainSync {
                val current = vm(a)
                assertFalse(current.chatState.historyLoaded)
                current.chatState.chooseComposerMode(false)
                if (expectExistingDraft) assertEquals(draft, current.chatState.composerText)
                else current.chatState.composerText = draft
                send.invoke(a, draft, false)
                clear.invoke(a)
                assertEquals(draft, current.chatState.composerText)
                assertTrue(current.chatState.messages.isEmpty())
                assertFalse(current.chatState.isStreaming)
                assertTrue(current.chatState.sessions.isEmpty())
            }
            assertEquals(old, ChatHistoryStore.loadSessions(context))
        }
        var activity: MainActivity? = null
        try {
            arm()
            val first = launch()
            activity = first
            await("first loader held") { HistoryHydrationFixtureGate.entrants.get() >= 1 }
            blocked(first, "unfinished draft before finish")
            ins.runOnMainSync { first.finish() }
            await("first destroyed") {
                var destroyed = false
                ins.runOnMainSync { destroyed = first.isDestroyed }
                destroyed
            }
            release()
            assertEquals(old, ChatHistoryStore.loadSessions(context))

            arm()
            val beforeRecreate = launch()
            activity = beforeRecreate
            await("second loader held") { HistoryHydrationFixtureGate.entrants.get() >= 1 }
            blocked(beforeRecreate, "draft before recreate")
            ins.runOnMainSync { beforeRecreate.recreate() }
            var replacement: MainActivity? = null
            await("replacement resumed") {
                ins.runOnMainSync {
                    replacement = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull { it !== beforeRecreate }
                }
                replacement != null
            }
            val recreated = checkNotNull(replacement)
            activity = recreated
            blocked(recreated, "draft before recreate", expectExistingDraft = true)
            release()
            await("history hydrated") {
                var loaded = false
                ins.runOnMainSync { loaded = vm(recreated).chatState.historyLoaded }
                loaded
            }
            ins.runOnMainSync {
                val state = vm(recreated).chatState
                assertEquals("draft before recreate", state.composerText)
                assertEquals(old, state.sessions.toList())
                assertTrue(state.messages.isEmpty())
                assertFalse(state.isStreaming)
                // Explicit clear after loading, with an older write queued first.
                select.invoke(recreated, old.single().id)
                newChat.invoke(recreated)
                clear.invoke(recreated)
                assertTrue(state.sessions.isEmpty())
            }
            await("explicit clear persisted") { ChatHistoryStore.loadSessions(context).isEmpty() }
            SystemClock.sleep(800)
            assertTrue("An older debounced snapshot restored cleared history", ChatHistoryStore.loadSessions(context).isEmpty())
            android.util.Log.i("HistoryHydrationRace", "blocked_send_clear_finish_recreate_draft_history_order_verified")
        } finally {
            release()
            ins.runOnMainSync { activity?.finish() }
        }
    }
}
