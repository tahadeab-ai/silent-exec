package com.silentexec.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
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
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test

class FreshChatLifecycleTest {
    @Test fun coldLaunchRetainsHistoryAndRecreationRetainsSelectedConversation() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        val first = ChatSession(id = "fixture-A", title = "Example A", messages = listOf(
            ChatMessage(role = ChatRole.USER, content = "Synthetic previous conversation A")))
        val second = ChatSession(id = "fixture-B", title = "Example B", messages = listOf(
            ChatMessage(role = ChatRole.USER, content = "Synthetic previous conversation B")))
        AppSettings(context).onboardingReadinessShown = true
        ChatHistoryStore.saveSessions(context, listOf(first, second))
        assertEquals(listOf(first.id, second.id), ChatHistoryStore.loadSessions(context).map { it.id })
        fun vm(activity: MainActivity) = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
        fun awaitActivity(excluded: MainActivity? = null): MainActivity {
            val deadline = SystemClock.uptimeMillis() + 25_000
            while (SystemClock.uptimeMillis() < deadline) {
                var found: MainActivity? = null
                ins.runOnMainSync {
                    found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull {
                            it !== excluded && vm(it).chatState.historyLoaded
                        }
                }
                if (found != null) return found!!
                SystemClock.sleep(100)
            }
            error("Activity or history hydration unavailable")
        }
        fun launch(): MainActivity {
            ins.startActivitySync(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            return awaitActivity()
        }
        val a = launch()
        ins.runOnMainSync {
            val state = vm(a).chatState
            assertTrue(state.messages.isEmpty())
            assertEquals(listOf(first.id, second.id), state.sessions.map { it.id })
            assertNotEquals(first.id, state.activeSessionId)
            // Invoke the exact same selection callback used by the history drawer.
            MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java)
                .apply { isAccessible = true }.invoke(a, second.id)
            assertEquals(second.id, state.activeSessionId)
            assertEquals(second.messages, state.messages.toList())
            assertTrue(state.acceptComposerText("unsent synthetic draft"))
            state.chooseComposerMode(true)
            a.recreate()
        }
        val recreated = awaitActivity(a)
        ins.runOnMainSync {
            val state = vm(recreated).chatState
            assertEquals(second.id, state.activeSessionId)
            assertEquals(second.messages, state.messages.toList())
            assertEquals("unsent synthetic draft", state.composerText)
            assertTrue(state.isAgentMode)
            assertFalse(vm(recreated).uiState.isRunning)
            // Delayed callbacks held by the retired drawer must not mutate the
            // recreated Activity's shared history, current chat or draft.
            val oldSessions = state.sessions.toList()
            MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java)
                .apply { isAccessible = true }.invoke(a, first.id)
            MainActivity::class.java.getDeclaredMethod("deleteChatSession", String::class.java)
                .apply { isAccessible = true }.invoke(a, second.id)
            MainActivity::class.java.getDeclaredMethod("newChatSession")
                .apply { isAccessible = true }.invoke(a)
            assertEquals(second.id, state.activeSessionId)
            assertEquals(second.messages, state.messages.toList())
            assertEquals(oldSessions, state.sessions.toList())
            assertEquals("unsent synthetic draft", state.composerText)
            recreated.finish()
        }
        ins.waitForIdleSync()
        val fresh = launch()
        ins.runOnMainSync {
            assertTrue(vm(fresh).chatState.messages.isEmpty())
            assertEquals(setOf(first.id, second.id), vm(fresh).chatState.sessions.map { it.id }.toSet())
            assertFalse(vm(fresh).uiState.isRunning)
            fresh.finish()
        }
        // Also test a fresh VM restoring an actual saved selection vs a new start,
        // including early messages persisted before async hydration.
        ins.runOnMainSync {
            val restored = ChatUiState()
            restored.prepareHistoryRestore(second.id)
            assertFalse(restored.hydrateHistory(listOf(first, second)))
            assertEquals(second.id, restored.activeSessionId)
            assertEquals(second.messages, restored.messages.toList())
            val raced = ChatUiState()
            raced.prepareHistoryRestore(second.id)
            val current = ChatSession(id = raced.activeSessionId, messages = listOf(
                ChatMessage(role = ChatRole.USER, content = "New message during loading")))
            raced.messages.addAll(current.messages)
            raced.sessions.add(current)
            assertTrue(raced.hydrateHistory(listOf(first, second)))
            assertEquals(current.id, raced.activeSessionId)
            assertEquals(current.messages, raced.messages.toList())
            assertEquals(listOf(current.id, first.id, second.id), raced.sessions.map { it.id })
            assertFalse(raced.hydrateHistory(emptyList()))
        }
    }

    @Test fun clearingAcrossRecreationAcknowledgesDiskBeforeShowingBlankAndKeepsNewConversation() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        val old = ChatSession(id = "clear-fixture-old", title = "Old conversation",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Old synthetic message")))
        AppSettings(context).onboardingReadinessShown = true
        ChatHistoryStore.saveSessions(context, listOf(old))
        fun vm(activity: MainActivity) = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
        fun awaitActivity(excluded: MainActivity? = null, requireLoaded: Boolean = true): MainActivity {
            val deadline = SystemClock.uptimeMillis() + 25_000
            while (SystemClock.uptimeMillis() < deadline) {
                var found: MainActivity? = null
                ins.runOnMainSync {
                    found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>().firstOrNull {
                            it !== excluded && (!requireLoaded || vm(it).chatState.historyLoaded)
                        }
                }
                if (found != null) return found!!
                SystemClock.sleep(100)
            }
            error("Activity or history unavailable")
        }
        fun launch(): MainActivity {
            ins.startActivitySync(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            return awaitActivity()
        }
        fun invoke(activity: MainActivity, method: String) {
            MainActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)
        }

        val original = launch()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        // Hold the actual production history queue, without blocking main.
        val barrier = ChatHistoryStore.saver(context).readAfterWrites {
            entered.countDown()
            check(release.await(35, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            ins.runOnMainSync {
                invoke(original, "clearChatSessions")
                val state = vm(original).chatState
                assertTrue(state.historyClearPending)
                assertEquals(listOf(old.id), state.sessions.map { it.id })
                original.recreate()
            }
            val recreated = awaitActivity(original, requireLoaded = false)
            ins.runOnMainSync {
                assertTrue(vm(recreated).chatState.historyClearPending)
                assertEquals(listOf(old.id), vm(recreated).chatState.sessions.map { it.id })
            }
            release.countDown()
            barrier.get(5, java.util.concurrent.TimeUnit.SECONDS)
            val cleared = awaitActivity(original)
            assertSame(recreated, cleared)
            assertTrue(ChatHistoryStore.loadSessions(context).isEmpty())
            val newId = arrayOf("")
            ins.runOnMainSync {
                val state = vm(cleared).chatState
                assertFalse(state.historyClearBlocked)
                assertTrue(state.sessions.isEmpty())
                assertTrue(state.messages.isEmpty())
                state.messages.add(ChatMessage(role = ChatRole.USER, content = "New synthetic message"))
                newId[0] = state.activeSessionId
                invoke(cleared, "persistCurrentChatSession")
                cleared.finish()
            }
            ins.waitForIdleSync()
            val fresh = launch()
            ins.runOnMainSync {
                assertTrue(vm(fresh).chatState.messages.isEmpty())
                assertEquals(listOf(newId[0]), vm(fresh).chatState.sessions.map { it.id })
                fresh.finish()
            }
        } finally {
            release.countDown()
        }
    }
}
