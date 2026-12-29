package com.silentexec.android

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import org.junit.Assert.*
import org.junit.Test

/**
 * Test-only diagnostic: exact Qwen 3.5 2B GGUF, actual PDF extraction,
 * production Chat dispatch + native inference, disk history and fresh Activity.
 * No provider, network, agent action, mocked completion, or personal data.
 * This invokes existing owned callbacks rather than testing a system file picker.
 */
class RealQwenChatContinuityFixtureTest {
    @Test
    fun realQwenAnswersFromRetainedPdfAndTextAfterFreshActivity() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("realQwenContinuityFixture"))
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        fun requireOffline() {
            assertNull(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork)
            assertNull(SilentExecAccessibilityService.get())
        }
        requireOffline()
        val filename = "Qwen3.5-2B-Q4_K_M.gguf"
        val model = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, filename)
        // Match the existing verified Warm/RealChatRetry fixture: the host
        // stages to app-private internal storage via run-as. On Android 34
        // run-as cannot necessarily access app-specific external storage.
        // The target app itself resolves and owns the production model path.
        val staged = File(ctx.filesDir, "ci-qwen-chat-continuity.gguf")
        val expectedSize = 1_280_835_840L
        val expectedSha = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"
        fun verifyArtifact(file: File) {
            assertTrue("Exact model fixture unavailable", file.isFile)
            assertEquals(expectedSize, file.length())
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals(expectedSha, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        }
        assertEquals(ctx.filesDir.canonicalFile, staged.canonicalFile.parentFile)
        assertNotEquals("Staging must be distinct from canonical model", staged.canonicalFile, model.canonicalFile)
        assertEquals(filename, model.name)
        assertFalse("Canonical fixture path must be absent", model.exists())
        verifyArtifact(staged)
        var ownsCanonical = false
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)
        val oldHistory = ChatHistoryStore.loadSessions(ctx)
        assertTrue("Fixture requires an empty disposable debug profile", oldHistory.isEmpty())

        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldContext = settings.contextWindowSize
        val oldKv = settings.kvCacheQuant
        val oldOut = settings.maxOutputTokens
        val oldTemp = settings.chatTemperature
        val oldThinking = settings.thinkingModeEnabled
        val oldPrompt = settings.chatSystemPrompt
        val oldOnboarding = settings.onboardingReadinessShown

        // Fresh unrelated six-digit facts, generated offline per run.
        // No keys in filenames, system prompt, or later user queries.
        val random = SecureRandom()
        val facts = listOf(100_000, 400_000, 700_000).map { base ->
            (base + random.nextInt(300_000)).toString()
        }
        val (primary, reserve, conversation) = facts
        val pdf = File.createTempFile("synthetic-stock-record-", ".pdf", ctx.cacheDir)
        val firstQuery = "My conversation identifier is $conversation. What is the PRIMARY CODE in the attached PDF? Reply with only the six digits."
        val secondQuery = "What is the RESERVE CODE in the previously attached PDF? Reply with only the six digits."
        val thirdQuery = "What was my conversation identifier from my first message? Reply with only the six digits."
        var activity: MainActivity? = null
        val failures = mutableListOf<String>()

        fun mark(stage: String) {
            requireOffline()
            inst.sendStatus(2, Bundle().apply { putString("real_qwen_continuity", stage) })
        }
        fun await(timeoutMs: Long, label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < deadline) {
                var ready = false
                inst.runOnMainSync { ready = predicate() }
                if (ready) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun launch(): Pair<MainActivity, SilentExecSessionViewModel> {
            val host = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = host
            awaitUiFixtureOwner(inst, host)
            lateinit var owner: SilentExecSessionViewModel
            inst.runOnMainSync { owner = ViewModelProvider(host)[SilentExecSessionViewModel::class.java] }
            await(20_000, "Chat history unavailable") { owner.chatState.historyLoaded }
            inst.runOnMainSync {
                assertSame(host, MainActivity.activeInstance)
                assertEquals(AgentTab.CHAT, owner.uiState.activeTab)
                assertFalse(owner.chatState.isAgentMode)
                assertEquals(filename, owner.uiState.activeModelFile)
                assertFalse(owner.uiState.thinkingModeEnabled)
            }
            return host to owner
        }
        fun close(host: MainActivity) {
            inst.runOnMainSync { host.finish() }
            await(30_000, "First Activity did not finish") {
                host.isDestroyed && MainActivity.activeInstance !== host
            }
            activity = null
        }
        fun send(host: MainActivity, vm: SilentExecSessionViewModel, query: String): ChatMessage {
            requireOffline()
            val state = vm.chatState
            var before = 0
            lateinit var ownerId: String
            inst.runOnMainSync {
                assertSame(host, MainActivity.activeInstance)
                assertTrue(state.historyLoaded)
                assertFalse(state.isStreaming)
                assertFalse(vm.chatModelWork.hasOutstandingWork())
                assertFalse(vm.agentModelWork.hasOutstandingWork())
                assertNull(vm.activeEngine)
                before = state.messages.size
                ownerId = state.activeSessionId
                // Same owned production send callback used by ChatScreen.
                MainActivity::class.java.getDeclaredMethod("sendChatMessage",
                    String::class.java, Boolean::class.javaPrimitiveType!!)
                    .apply { isAccessible = true }.invoke(host, query, false)
            }
            // 2B CPU inference is slow on a hosted emulator; never retry an
            // uncertain dispatch. A timed-out generation is not a pass.
            await(300_000, "Chat reply did not complete within 300 s") {
                state.messages.size == before + 2 && !state.isStreaming && !state.isModelLoading &&
                    !vm.chatModelWork.hasOutstandingWork() && !state.historySavePending
            }
            lateinit var completed: ChatMessage
            inst.runOnMainSync {
                assertSame(host, MainActivity.activeInstance)
                assertEquals(ownerId, state.activeSessionId)
                assertNull(state.historySaveFailure)
                assertEquals(ChatRole.USER, state.messages[before].role)
                assertEquals(query, state.messages[before].content)
                completed = state.messages[before + 1]
                assertFalse(completed.isStreaming)
                assertFalse(vm.agentModelWork.hasOutstandingWork())
                assertNull(vm.activeEngine)
                requireOffline()
            }
            return completed
        }
        val numericCode = Regex("(?<![0-9])[0-9]{6}(?![0-9])")
        fun checkAnswer(stage: String, m: ChatMessage, expected: String, hidden: List<String>) {
            val t = m.telemetry
            val realReply = m.role == ChatRole.ASSISTANT && t?.engineLabel == "Local (llama.cpp)" &&
                (t?.tokenCount ?: 0) > 0
            // Exact distinct six-digit response, without another six-digit code.
            // Other prose/formatting is tolerated, not a wrong or competing code.
            val codes = numericCode.findAll(m.content).map { it.value }.toList()
            val noHidden = hidden.none { it in m.content || it in m.reasoningContent }
            val pass = realReply && codes == listOf(expected) && noHidden
            if (!pass) failures.add(stage)
            mark("$stage:${if (pass) "PASS" else "FAIL"}")
            // Evidence contains only stage/booleans and metrics, never prompt or reply.
            inst.sendStatus(2, Bundle().apply {
                putString("real_qwen_metrics",
                    "$stage local=$realReply expected_code=${codes == listOf(expected)} hidden_absent=$noHidden " +
                        "tokens=${t?.tokenCount ?: 0} ttft_sec=${t?.ttftSec ?: 0.0} tokens_per_sec=${t?.tokensPerSec ?: 0.0}")
            })
        }

        try {
            requireOffline()
            val modelDir = checkNotNull(model.parentFile)
            assertTrue("App-owned canonical model directory unavailable", modelDir.isDirectory)
            // The shell checked capacity for two copies; recheck actual
            // destination headroom after staging. Never overwrite an existing model.
            assertTrue("Canonical storage has insufficient free space",
                modelDir.usableSpace >= expectedSize + 256L * 1024 * 1024)
            assertTrue("Canonical fixture reservation failed", model.createNewFile())
            ownsCanonical = true
            val copied = staged.inputStream().buffered().use { source ->
                model.outputStream().buffered().use { target -> source.copyTo(target, 128 * 1024) }
            }
            assertEquals("Canonical model copy size", expectedSize, copied)
            verifyArtifact(model)
            assertTrue("Verified internal staging removal failed", staged.delete())
            assertFalse(staged.exists())
            mark("canonical_model_transfer_verified")
            PDFBoxResourceLoader.init(ctx)
            PDDocument().use { doc ->
                val page = PDPage()
                doc.addPage(page)
                PDPageContentStream(doc, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.newLineAtOffset(50f, 680f)
                    stream.showText("PRIMARY CODE: $primary")
                    stream.newLineAtOffset(0f, -20f)
                    stream.showText("RESERVE CODE: $reserve")
                    stream.endText()
                }
                doc.save(pdf)
            }
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = filename
            settings.contextWindowSize = 4096
            settings.kvCacheQuant = "Q4_0"
            settings.maxOutputTokens = 64
            settings.chatTemperature = 0f
            settings.thinkingModeEnabled = false
            settings.chatSystemPrompt = "Answer the user's question accurately and briefly."
            settings.onboardingReadinessShown = true
            mark("pinned_model_verified_offline")
            withFixtureLocale(inst, "en") {
                val (first, vm1) = launch()
                lateinit var session: String
                inst.runOnMainSync {
                    assertTrue(vm1.chatState.messages.isEmpty())
                    assertTrue(vm1.chatState.pendingAttachments.isEmpty())
                    session = vm1.chatState.activeSessionId
                    MainActivity::class.java.getDeclaredMethod("attachDocumentUri", Uri::class.java)
                        .apply { isAccessible = true }.invoke(first, Uri.fromFile(pdf))
                }
                await(20_000, "PDF extraction unavailable") { vm1.chatState.pendingAttachments.size == 1 }
                inst.runOnMainSync {
                    val a = vm1.chatState.pendingAttachments.single()
                    val text = a.extractedText.orEmpty()
                    assertNull(a.extractionError)
                    assertTrue("Primary fact extraction missing", "PRIMARY CODE: $primary" in text)
                    assertTrue("Reserve fact extraction missing", "RESERVE CODE: $reserve" in text)
                }
                mark("actual_pdf_extracted")
                val initial = send(first, vm1, firstQuery)
                checkAnswer("primary_pdf_answer", initial, primary, listOf(reserve, conversation))
                inst.runOnMainSync {
                    assertTrue(vm1.chatState.pendingAttachments.isEmpty())
                    assertTrue(vm1.llamaEngine.isLoadedFor(model))
                    assertTrue(vm1.llamaEngine.nativeGetLoadedModelGeneration(model.absolutePath) > 0)
                    inst.sendStatus(2, Bundle().apply {
                        putString("real_qwen_context", vm1.llamaEngine.getActiveContextSize().toString())
                    })
                }
                val saved = ChatHistoryStore.loadSessions(ctx).single { it.id == session }
                assertEquals(2, saved.messages.size)
                val evidence = checkNotNull(saved.messages.first().attachmentEvidence).items.single()
                assertFalse(evidence.extractionFailed)
                assertFalse(evidence.excerpt)
                assertTrue("Reserve not retained", "RESERVE CODE: $reserve" in evidence.text)
                assertTrue("Ordinary text not retained", conversation in saved.messages.first().content)
                assertTrue("Fixture PDF deletion failed", pdf.delete())
                assertFalse(pdf.exists())
                mark("history_evidence_verified_source_deleted")
                close(first)

                // A genuinely new Activity and VM: reopening the exact
                // disk-saved session, not merely retaining prior UI state.
                val (second, vm2) = launch()
                assertNotSame(vm1, vm2)
                inst.runOnMainSync {
                    assertNotEquals(session, vm2.chatState.activeSessionId)
                    assertTrue("Fresh session must not inherit history", vm2.chatState.messages.isEmpty())
                    assertTrue(vm2.chatState.pendingAttachments.isEmpty())
                    MainActivity::class.java.getDeclaredMethod("selectChatSession", String::class.java)
                        .apply { isAccessible = true }.invoke(second, session)
                    assertEquals(session, vm2.chatState.activeSessionId)
                    assertEquals(saved.messages, vm2.chatState.messages.toList())
                    assertTrue(vm2.chatState.pendingAttachments.isEmpty())
                }
                assertFalse(pdf.exists())
                mark("fresh_vm_reopened_exact_history")
                val followup = send(second, vm2, secondQuery)
                checkAnswer("retained_pdf_answer", followup, reserve, listOf(primary, conversation))
                inst.runOnMainSync {
                    assertTrue(vm2.llamaEngine.isLoadedFor(model))
                    assertTrue(vm2.llamaEngine.nativeGetLoadedModelGeneration(model.absolutePath) > 0)
                    inst.sendStatus(2, Bundle().apply {
                        putString("real_qwen_context", vm2.llamaEngine.getActiveContextSize().toString())
                    })
                }
                val ordinary = send(second, vm2, thirdQuery)
                checkAnswer("prior_text_answer", ordinary, conversation, listOf(primary, reserve))
                // If either prior model reply echoed a hidden answer, the
                // dependent later exact answer is not standalone evidence.
                if (reserve in initial.content || reserve in initial.reasoningContent ||
                    conversation in initial.content || conversation in initial.reasoningContent ||
                    conversation in followup.content || conversation in followup.reasoningContent) {
                    failures.add("prior_reply_contamination")
                    mark("prior_reply_contamination:FAIL")
                } else mark("prior_reply_contamination:PASS")
                val after = ChatHistoryStore.loadSessions(ctx).single { it.id == session }
                assertEquals(6, after.messages.size)
                assertEquals(saved.messages.first().attachmentEvidence, after.messages.first().attachmentEvidence)
                assertTrue(after.messages.drop(1).all { it.attachmentEvidence == null })
                inst.runOnMainSync { assertTrue(vm2.chatState.pendingAttachments.isEmpty()) }
                mark("all_turns_saved_without_reattachment")
                close(second)
            }
            assertTrue("Exact semantic gate(s) failed: ${failures.joinToString()}", failures.isEmpty())
        } finally {
            try {
                activity?.let { host -> close(host) }
                inst.waitForIdleSync()
            } finally {
                pdf.delete()
                try {
                    settings.inferenceSource = oldSource
                    settings.activeModelFile = oldModel
                    settings.contextWindowSize = oldContext
                    settings.kvCacheQuant = oldKv
                    settings.maxOutputTokens = oldOut
                    settings.chatTemperature = oldTemp
                    settings.thinkingModeEnabled = oldThinking
                    settings.chatSystemPrompt = oldPrompt
                    settings.onboardingReadinessShown = oldOnboarding
                } finally {
                    try {
                        ChatHistoryStore.saveSessions(ctx, oldHistory)
                    } finally {
                        // Remove only the canonical file this fixture atomically
                        // reserved. Shell cleanup covers a killed disposable process.
                        if (ownsCanonical && model.exists()) {
                            assertTrue("Canonical fixture cleanup failed", model.delete())
                        }
                    }
                }
            }
        }
    }
}
