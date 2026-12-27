package com.silentexec.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.*
import com.silentexec.android.exec.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class YouTubeCheckpointAdmissionTest {
    private val goal = "open YouTube and search for llms"
    private fun task(id: String, modelFree: Boolean = false) = PersistedTaskState(
        goal = id, workingMemory = AgentWorkingMemory(id), checkpointId = id, modelFree = modelFree
    )

    private fun fixture(block: (Context) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test_youtube_checkpoint_${UUID.randomUUID()}"
        val ctx = object : ContextWrapper(target) {
            override fun getSharedPreferences(nameIgnored: String?, mode: Int): SharedPreferences =
                target.getSharedPreferences(name, mode)
        }
        try { block(ctx) }
        finally { TaskStateStore.clear(ctx); target.deleteSharedPreferences(name) }
    }

    private fun agent(
        ctx: Context,
        languageCode: String = "en",
        phase: (AgentPhase) -> Unit = {},
        dispatch: (ActionCommand, Boolean, () -> Boolean) -> Boolean
    ) = AgentOrchestrator(
        context = ctx,
        settings = AppSettings().apply {
            language = languageCode
            fastRouterEnabled = true
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE
        },
        observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
        customDecider = { error("Model must not run") },
        phaseObserver = phase,
        youtubeSearchIntent = dispatch
    )

    private fun runAgent(agent: AgentOrchestrator): AgentTraceEvent {
        val events = mutableListOf<AgentTraceEvent>()
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        return events.last()
    }

    @Test fun occupiedSlotPreservesExistingTaskAndReportsBothLanguages() = fixture { ctx ->
        for ((lang, modelFree) in listOf("en" to false, "ar" to true)) {
            val existing = task("prior task", modelFree)
            assertTrue(TaskStateStore.save(ctx, existing))
            val runner = agent(ctx, lang) { _, _, _ -> error("Existing task replaced") }
            val failure = runAgent(runner) as AgentTraceEvent.Failed
            assertTrue(failure.message.contains(if (lang == "en") "already saved" else "مهمة متوقفة محفوظة"))
            assertEquals(existing, TaskStateStore.load(ctx))
            assertFalse(runner.mayHaveDispatchedYouTubeSearch())
            assertTrue(TaskStateStore.clearIfCurrent(ctx, existing))
        }
    }

    @Test fun unreadableCheckpointBlocksDispatchUntilExplicitIsolation() = fixture { ctx ->
        val prefs = ctx.getSharedPreferences("fixture", Context.MODE_PRIVATE)
        val slot = "active_model_free_task_v1_json"
        val raw = "invalid saved checkpoint"
        assertTrue(prefs.edit().putString(slot, raw).commit())
        val runner = agent(ctx) { _, _, _ -> error("Unconfirmed recovery dispatched") }
        assertTrue((runAgent(runner) as AgentTraceEvent.Failed).message.contains("unreadable"))
        assertEquals(raw, prefs.all[slot])
        val recovery = checkNotNull(TaskStateStore.unreadableRecovery(ctx))
        assertEquals(UnreadableTaskKind.ISOLATABLE, recovery.kind)
        val handle = checkNotNull(recovery.handleId)
        assertEquals(raw, prefs.all[slot])
        assertEquals(TaskQuarantineResult.ISOLATED, TaskStateStore.quarantineUnreadable(ctx, handle))
        assertEquals(raw, prefs.all["unreadable_task_quarantine_raw_v1"])
        assertFalse(prefs.all.containsKey(slot))
        var calls = 0
        val fresh = agent(ctx) { _, _, _ -> calls++; false }
        assertTrue((runAgent(fresh) as AgentTraceEvent.Failed).message.contains("no browser was opened"))
        assertEquals(1, calls)
        assertNull(TaskStateStore.load(ctx))
        assertEquals(raw, prefs.all["unreadable_task_quarantine_raw_v1"])
    }


    @Test fun oversizedLegacyCheckpointPreservesExactPrivateFileBeforeFreshAgentAdmission() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test_youtube_large_checkpoint_${UUID.randomUUID()}"
        val archiveDir = java.io.File(target.noBackupFilesDir, name)
        assertTrue(archiveDir.mkdir())
        val ctx = object : ContextWrapper(target) {
            override fun getSharedPreferences(nameIgnored: String?, mode: Int): SharedPreferences =
                target.getSharedPreferences(name, mode)
            override fun getNoBackupFilesDir(): java.io.File = archiveDir
        }
        val slot = "active_model_free_task_v1_json"
        val raw = "مهمة قديمة 🧪" + "!".repeat(TaskStateStore.MAX_CHECKPOINT_ENCODED_CHARS)
        try {
            val prefs = ctx.getSharedPreferences("fixture", Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putString(slot, raw).commit())
            assertEquals(raw, prefs.all[slot])
            assertTrue((runAgent(agent(ctx) { _, _, _ -> error("Unconfirmed dispatch") }) as AgentTraceEvent.Failed)
                .message.contains("unreadable"))
            val recovery = checkNotNull(TaskStateStore.unreadableRecovery(ctx))
            assertEquals(UnreadableTaskKind.ISOLATABLE, recovery.kind)
            val handle = checkNotNull(recovery.handleId)
            val file = archiveDir.resolve(LegacyCheckpointArchive.FILE_NAME)
            assertFalse(file.exists())
            assertEquals(TaskQuarantineResult.ISOLATED, TaskStateStore.quarantineUnreadable(ctx, handle))
            assertFalse(prefs.all.containsKey(slot))
            assertFalse(prefs.all.containsKey("unreadable_task_quarantine_raw_v1"))
            assertTrue(file.isFile)
            val header = ("SilentExec checkpoint UTF-16 v2\u0000" + slot + "\u0000").toByteArray(Charsets.UTF_8)
            java.io.DataInputStream(java.io.BufferedInputStream(file.inputStream())).use { input ->
                val readHeader = ByteArray(header.size)
                input.readFully(readHeader)
                assertArrayEquals(header, readHeader)
                assertEquals(raw.length, input.readInt())
                raw.forEach { expected -> assertEquals(expected.code, input.readUnsignedShort()) }
                assertEquals(-1, input.read())
            }
            var calls = 0
            val fresh = agent(ctx) { _, _, _ -> calls++; false }
            assertTrue((runAgent(fresh) as AgentTraceEvent.Failed).message.contains("no browser was opened"))
            assertEquals(1, calls)
            assertNull(TaskStateStore.load(ctx))
            assertTrue(file.isFile)
            assertEquals(LegacyCheckpointArchive.FILE_NAME, prefs.all["unreadable_task_quarantine_file_v2"])
        } finally {
            TaskStateStore.clear(ctx)
            target.deleteSharedPreferences(name)
            archiveDir.listFiles()?.forEach { it.delete() }
            archiveDir.delete()
        }
    }

    @Test fun unavailableIntentRetiresOnlyItsOwnFreshRecord() = fixture { ctx ->
        var calls = 0
        val runner = agent(ctx) { _, _, _ ->
            calls++
            val saved = TaskStateStore.load(ctx)!!
            assertEquals(goal, saved.goal)
            assertTrue(saved.modelFree)
            false
        }
        val result = runAgent(runner) as AgentTraceEvent.Failed
        assertTrue(result.message.contains("no browser was opened"))
        assertEquals(1, calls)
        assertNull(TaskStateStore.load(ctx))
        assertFalse(runner.mayHaveDispatchedYouTubeSearch())
    }

    @Test fun priorTaskCreatedDuringApprovalBlocksFreshAdmission() = fixture { ctx ->
        val existing = task("race")
        val runner = agent(ctx, phase = {
            if (it == AgentPhase.APPROVAL) assertTrue(TaskStateStore.save(ctx, existing))
        }) { _, _, _ -> error("Racing task replaced") }
        assertTrue((runAgent(runner) as AgentTraceEvent.Failed).message.contains("already saved"))
        assertEquals(existing, TaskStateStore.load(ctx))
    }

    @Test fun replacementBeforeFinalHandoffRemainsUntouched() = fixture { ctx ->
        val newer = task("newer task")
        val runner = agent(ctx) { _, _, admit ->
            assertTrue(TaskStateStore.save(ctx, newer))
            assertFalse(admit())
            false
        }
        assertTrue((runAgent(runner) as AgentTraceEvent.Failed).message.contains("no search was dispatched"))
        assertEquals(newer, TaskStateStore.load(ctx))
        assertFalse(runner.mayHaveDispatchedYouTubeSearch())
    }

    @Test fun cancellationDuringApprovalPreservesPriorTask() = fixture { ctx ->
        val existing = task("prior")
        assertTrue(TaskStateStore.save(ctx, existing))
        lateinit var runner: AgentOrchestrator
        runner = agent(ctx, phase = { if (it == AgentPhase.APPROVAL) runner.cancel() }) {
                _, _, _ -> error("Cancelled search dispatched")
        }
        assertEquals(AgentTraceEvent.Cancelled, runAgent(runner))
        assertEquals(existing, TaskStateStore.load(ctx))
        assertFalse(runner.mayHaveDispatchedYouTubeSearch())
    }

    @Test fun cancellationDuringDispatchPhaseRetiresOnlyOwnRecord() = fixture { ctx ->
        lateinit var runner: AgentOrchestrator
        runner = agent(ctx, phase = { if (it == AgentPhase.DISPATCH) runner.cancel() }) {
                _, _, _ -> error("Cancelled search dispatched")
        }
        assertEquals(AgentTraceEvent.Cancelled, runAgent(runner))
        assertNull(TaskStateStore.load(ctx))
        assertFalse(runner.mayHaveDispatchedYouTubeSearch())
    }
}
