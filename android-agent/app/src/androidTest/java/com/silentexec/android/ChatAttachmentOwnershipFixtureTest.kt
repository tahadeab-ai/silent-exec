package com.silentexec.android

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Synthetic offline fixture; invokes production navigation and extraction callbacks. */
class ChatAttachmentOwnershipFixtureTest {
    @Test fun pendingAndLateAttachmentsNeverCrossConversationScope() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        fun offline() {
            assertNull(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork)
        }
        offline()
        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldOnboarding = settings.onboardingReadinessShown
        SkillRegistry.init(ctx)
        val oldSkill = SkillRegistry.listSkills().first { it.id == "math_evaluator" }.enabled
        val oldHistory = ChatHistoryStore.loadSessions(ctx)
        val key = UUID.randomUUID().toString()
        val a = ChatSession(id = "fixture-a-$key", title = "Synthetic A",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Synthetic A history")))
        val b = ChatSession(id = "fixture-b-$key", title = "Synthetic B",
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Synthetic B history")))
        val marker = "PRIVATE-SYNTHETIC-A-$key"
        val file = File.createTempFile("attachment-ownership-", ".txt", ctx.cacheDir)
        file.writeText(marker)
        fun mark(phase: String) {
            offline()
            inst.sendStatus(2, Bundle().apply { putString("attachment_scope", phase) })
        }
        fun invoke(activity: MainActivity, method: String) {
            MainActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)
        }
        fun select(activity: MainActivity, id: String) {
            MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java)
                .apply { isAccessible = true }.invoke(activity, id)
        }
        fun attach(activity: MainActivity) {
            MainActivity::class.java.getDeclaredMethod("attachDocumentUri", Uri::class.java)
                .apply { isAccessible = true }.invoke(activity, Uri.fromFile(file))
        }
        fun waitFor(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                inst.runOnMainSync { ready = predicate() }
                if (ready) return
                SystemClock.sleep(50)
            }
            error(message)
        }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = "fixture-no-model-$key.gguf"
            settings.onboardingReadinessShown = true
            // Verify the persisted disabled state and explicit re-enable across
            // registry hydration rather than relying on in-memory defaults.
            assertTrue(SkillRegistry.toggleSkill("math_evaluator", false))
            SkillRegistry.init(ctx)
            assertFalse(SkillRegistry.listSkills().first { it.id == "math_evaluator" }.enabled)
            assertTrue(SkillRegistry.toggleSkill("math_evaluator", true))
            SkillRegistry.init(ctx)
            assertTrue(SkillRegistry.listSkills().first { it.id == "math_evaluator" }.enabled)
            ChatHistoryStore.saveSessions(ctx, listOf(a, b))
            withFixtureLocale(inst, "en") {
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
                    val state = vm.chatState
                    waitFor("History hydration unavailable") { state.historyLoaded }
                    var oldScope = ""
                    inst.runOnMainSync {
                        select(activity, a.id)
                        oldScope = state.attachmentDraftScopeId
                        attach(activity)
                    }
                    waitFor("Synthetic attachment not extracted") { state.pendingAttachments.size == 1 }
                    inst.runOnMainSync {
                        assertEquals(marker, state.pendingAttachments.single().extractedText)
                        assertTrue(state.acceptComposerText("unsent synthetic text"))
                        select(activity, a.id)
                        assertEquals(oldScope, state.attachmentDraftScopeId)
                        assertEquals(marker, state.pendingAttachments.single().extractedText)
                        assertEquals("unsent synthetic text", state.composerText)
                    }
                    mark("same-session-retained")

                    inst.runOnMainSync {
                        invoke(activity, "newChatSession")
                        assertNotEquals(a.id, state.activeSessionId)
                        assertFalse(state.ownsAttachmentDraftScope(oldScope))
                        assertTrue(state.pendingAttachments.isEmpty())
                        assertEquals("unsent synthetic text", state.composerText)
                        select(activity, b.id)
                        assertEquals(b.id, state.activeSessionId)
                        assertTrue(state.pendingAttachments.isEmpty())
                        assertEquals(b.messages, state.messages.toList())
                    }
                    mark("new-and-select-clear")

                    // Explicit local tool will refuse if any attachment leaked.
                    // No actual model, network, device action, or remote provider.
                    inst.runOnMainSync {
                        state.chooseComposerMode(false)
                        state.acceptComposerText("")
                        MainActivity::class.java.getDeclaredMethod("sendChatMessage", String::class.java, Boolean::class.javaPrimitiveType!!)
                            .apply { isAccessible = true }.invoke(activity, "/skill eval_math 6 * 7", false)
                        assertEquals(b.id, state.activeSessionId)
                        assertEquals(b.messages.size + 2, state.messages.size)
                        assertEquals("42", state.messages.last().content)
                        assertEquals(listOf("math_evaluator"), state.messages.last().usedSkills)
                        assertTrue(state.messages.all { it.attachmentEvidence == null && it.attachmentNames.isEmpty() })
                        assertFalse(state.messages.any { marker in it.content })
                        assertFalse(vm.chatModelWork.hasOutstandingWork())
                        assertNull(vm.activeEngine)
                    }
                    val saved = ChatHistoryStore.loadSessions(ctx).first { it.id == b.id }
                    assertTrue(saved.messages.all { it.attachmentEvidence == null && it.attachmentNames.isEmpty() })
                    assertFalse(saved.messages.any { marker in it.content })
                    mark("other-chat-send-clean")

                    inst.runOnMainSync {
                        select(activity, a.id)
                        attach(activity)
                    }
                    waitFor("Second synthetic attachment unavailable") { state.pendingAttachments.size == 1 }
                    inst.runOnMainSync {
                        select(activity, b.id)
                        assertTrue(state.pendingAttachments.isEmpty())
                        select(activity, a.id)
                        assertTrue(state.pendingAttachments.isEmpty())
                    }
                    mark("select-return-no-resurrection")

                    // Initiate the real extractor on the main thread and select
                    // A -> B -> A before its completion can run on main.
                    // Match the explicit stale-result outcome, not a fixed sleep.
                    inst.uiAutomation.executeAndWaitForEvent({
                        inst.runOnMainSync {
                            val before = state.attachmentDraftScopeId
                            attach(activity)
                            select(activity, b.id)
                            select(activity, a.id)
                            assertEquals(a.id, state.activeSessionId)
                            assertFalse(state.ownsAttachmentDraftScope(before))
                        }
                    }, { event ->
                        event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString().contains("The chat changed while reading the file") }
                    }, 15_000).recycle()
                    inst.runOnMainSync {
                        assertEquals(a.id, state.activeSessionId)
                        assertTrue(state.pendingAttachments.isEmpty())
                        assertFalse(state.messages.any { marker in it.content })
                        attach(activity)
                    }
                    waitFor("New owned extraction did not recover") { state.pendingAttachments.size == 1 }
                    inst.runOnMainSync {
                        assertEquals(marker, state.pendingAttachments.single().extractedText)
                        MainActivity::class.java.getDeclaredMethod("deleteChatSession", String::class.java)
                            .apply { isAccessible = true }.invoke(activity, a.id)
                        assertNotEquals(a.id, state.activeSessionId)
                        assertTrue(state.pendingAttachments.isEmpty())
                        assertFalse(state.sessions.any { it.id == a.id })
                    }
                    mark("late-aba-rejected-and-delete-clears")
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            file.delete()
            try {
                assertTrue(SkillRegistry.toggleSkill("math_evaluator", oldSkill))
                SkillRegistry.init(ctx)
                assertEquals(oldSkill, SkillRegistry.listSkills().first { it.id == "math_evaluator" }.enabled)
            } finally {
                settings.inferenceSource = oldSource
                settings.activeModelFile = oldModel
                settings.onboardingReadinessShown = oldOnboarding
                ChatHistoryStore.saveSessions(ctx, oldHistory)
            }
        }
    }
}
