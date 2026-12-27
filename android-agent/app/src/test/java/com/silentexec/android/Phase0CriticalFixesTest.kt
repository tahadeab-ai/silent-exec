package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.TreeCompressor
import com.silentexec.android.exec.UiActionDriver
import com.silentexec.android.exec.UiClickOutcome
import com.silentexec.android.exec.UiTypeOutcome
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.net.RemoteModelMetadata
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.nlp.ThinkStreamParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

class Phase0CriticalFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // SLICE 1: Accessibility Gestures & Honest NotImplemented Results
    // =========================================================================

    @Test
    fun slice1_accessibilityServiceConfigEnablesGesturesAndReportViewIds() {
        val candidates = listOf(
            File("src/main/res/xml/accessibility_service_config.xml"),
            File("app/src/main/res/xml/accessibility_service_config.xml"),
            File("android-agent/app/src/main/res/xml/accessibility_service_config.xml")
        )
        val xmlFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate accessibility_service_config.xml from ${File(".").absolutePath}")
        val xml = xmlFile.readText()
        assertTrue(
            "accessibility_service_config.xml must declare android:canPerformGestures=\"true\"",
            xml.contains("android:canPerformGestures=\"true\"")
        )
        assertTrue(
            "accessibility_service_config.xml must include flagReportViewIds in android:accessibilityFlags",
            xml.contains("flagReportViewIds")
        )
    }

    @Test
    fun slice1_clickOrdersNodeClickThenGestureTapThenShizukuWithVerification() {
        val callOrder = mutableListOf<String>()
        var sig = "sig_before"
        val driver = object : UiActionDriver {
            override fun activePackageName() = "com.example.app"
            override fun computeScreenSignature() = sig
            override fun focusedNodeSummary(): String? = null
            override fun performUiClickVerified(target: String) = UiClickOutcome.Failed("legacy path")
            override fun performNodeClick(target: String): UiClickOutcome {
                callOrder.add("ACTION_CLICK")
                return UiClickOutcome.Failed("node not clickable")
            }
            override fun performGestureTap(target: String): UiClickOutcome {
                callOrder.add("dispatchGesture")
                sig = "sig_after"
                return UiClickOutcome.Dispatched("gesture tapped $target")
            }
            override fun performShizukuTap(target: String): UiClickOutcome {
                callOrder.add("Shizuku")
                return UiClickOutcome.Dispatched("shizuku tapped $target")
            }
            override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean) =
                UiTypeOutcome.Failed("unused")
            override fun performUiScroll(direction: String) = false
            override fun performUiBack() = false
            override fun performUiHome() = false
            override fun awaitSettled(maxWaitMs: Long) = true
        }

        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { driver })
        val res = executor.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "#1", platform = Platform.ANDROID, confidence = 0.95)
        )
        assertTrue("Expected verified Success after gesture tap, got $res", res is ActionExecutionResult.Success && res.verified)
        assertEquals(listOf("ACTION_CLICK", "dispatchGesture"), callOrder)

        // When both ACTION_CLICK and dispatchGesture fail, Shizuku is tried third
        callOrder.clear()
        sig = "sig_before_2"
        val driverShizukuFallback = object : UiActionDriver {
            override fun activePackageName() = "com.example.app"
            override fun computeScreenSignature() = sig
            override fun focusedNodeSummary(): String? = null
            override fun performUiClickVerified(target: String) = UiClickOutcome.Failed("legacy path")
            override fun performNodeClick(target: String): UiClickOutcome {
                callOrder.add("ACTION_CLICK")
                return UiClickOutcome.Failed("node failed")
            }
            override fun performGestureTap(target: String): UiClickOutcome {
                callOrder.add("dispatchGesture")
                return UiClickOutcome.Failed("gesture failed")
            }
            override fun performShizukuTap(target: String): UiClickOutcome {
                callOrder.add("Shizuku")
                sig = "sig_after_2"
                return UiClickOutcome.Dispatched("shizuku tapped $target")
            }
            override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean) =
                UiTypeOutcome.Failed("unused")
            override fun performUiScroll(direction: String) = false
            override fun performUiBack() = false
            override fun performUiHome() = false
            override fun awaitSettled(maxWaitMs: Long) = true
        }
        val executor2 = AndroidActionExecutor(context = null, uiDriverProvider = { driverShizukuFallback })
        val res2 = executor2.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "#1", platform = Platform.ANDROID, confidence = 0.95)
        )
        assertTrue("Expected verified Success after Shizuku fallback, got $res2", res2 is ActionExecutionResult.Success && res2.verified)
        assertEquals(listOf("ACTION_CLICK", "dispatchGesture", "Shizuku"), callOrder)
    }

    @Test
    fun slice1_unimplementedActionsAndOpenFileReturnNotImplementedInsteadOfFakeSuccess() {
        val executor = AndroidActionExecutor(context = null)
        val unimplementedRes = executor.executeVerified(
            ActionCommand(ActionType.SET_BRIGHTNESS, target = "50", platform = Platform.ANDROID, confidence = 0.9),
            confirmed = true
        )
        assertTrue("SET_BRIGHTNESS should return NotImplemented, got $unimplementedRes", unimplementedRes is ActionExecutionResult.NotImplemented)

        val openFileRes = executor.executeVerified(
            ActionCommand(ActionType.OPEN_FILE, target = "/sdcard/Download/test.pdf", platform = Platform.ANDROID, confidence = 0.9),
            confirmed = true
        )
        assertTrue("OPEN_FILE without valid handler must return NotImplemented, got $openFileRes", openFileRes is ActionExecutionResult.NotImplemented)
    }

    // =========================================================================
    // SLICE 2: Model Download & Byte Verification
    // =========================================================================

    @Test
    fun slice2_catalogFixesQwenSizeAndDownloaderNeverDeletesValidFileOnCatalogMismatch() {
        val qwen = ModelCatalog.findByFilename("Qwen3.5-2B-Q4_K_M.gguf")!!
        assertEquals(1_280_835_840L, qwen.sizeBytes)

        val dir = tempFolder.newFolder("models_catalog_mismatch")
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val server = startLocalByteServer(payload, eTag = "\"etag-v1\"")
        try {
            val url = "http://127.0.0.1:${server.port}/model.gguf"
            // Catalog says 999_999L (advisory mismatch!), real HEAD Content-Length is 1024L
            val item = ModelReleaseItem(
                tag = "curated-edge",
                filename = "Qwen3.5-2B-Q4_K_M.gguf",
                sizeBytes = 999_999L,
                downloadUrl = url,
                checksumsUrl = null,
                description = "test"
            )
            val downloader = ModelDownloader(dir, freeSpaceProvider = { 100_000_000L })
            val res = downloader.downloadModelItemWithState(item)
            assertTrue("Download should succeed using HEAD Content-Length, got $res", res.isSuccess)
            val file = res.getOrThrow()
            assertTrue("Completed file must NOT be deleted due to catalog size mismatch", file.exists())
            assertEquals(1024L, file.length())
        } finally {
            server.close()
        }
    }

    @Test
    fun slice2_headMetadataStatFsCheck206ResumeAndStalePartCleanup() {
        val dir = tempFolder.newFolder("models_resume_statfs")
        val stalePart = File(dir, "old.gguf.part").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(System.currentTimeMillis() - 8L * 24L * 60L * 60L * 1000L)
        }
        val freshPart = File(dir, "fresh.gguf.part").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(System.currentTimeMillis() - 1L * 24L * 60L * 60L * 1000L)
        }

        // Low free space (less than +10% margin) must fail fast before downloading
        val fullPayload = ByteArray(2000) { (it % 97).toByte() }
        val item = ModelReleaseItem(
            tag = "test",
            filename = "fresh.gguf",
            sizeBytes = 2000L,
            downloadUrl = "http://127.0.0.1:1/unused",
            checksumsUrl = null,
            description = "test"
        )
        val lowSpaceDownloader = ModelDownloader(
            modelsDir = dir,
            freeSpaceProvider = { 2000L }, // needs at least 1997 * 1.10 = 2196 bytes
            headMetadataProvider = { RemoteModelMetadata(contentLength = 2000L, eTag = "\"v1\"", acceptsRanges = true) }
        )
        val lowSpaceRes = lowSpaceDownloader.downloadModelItemWithState(item)
        assertTrue("Must fail when free space < remaining + 10% margin", lowSpaceRes.isFailure)
        assertFalse("Stale .part (> 7 days) must be cleaned", stalePart.exists())
        assertTrue("Fresh .part (< 7 days) must be retained", freshPart.exists())

        // Verify HTTP 206 Range resume appends remaining bytes and verifies total length
        val resumeFile = File(dir, "resume.gguf.part").apply {
            writeBytes(fullPayload.copyOfRange(0, 500))
        }
        val server = startLocalByteServer(fullPayload, eTag = "\"etag-r1\"")
        try {
            val resumeItem = item.copy(
                filename = "resume.gguf",
                downloadUrl = "http://127.0.0.1:${server.port}/resume.gguf"
            )
            val okDownloader = ModelDownloader(dir, freeSpaceProvider = { 10_000_000L })
            val statuses = mutableListOf<DownloadStatus>()
            val res = okDownloader.downloadModelItemWithState(resumeItem) { statuses.add(it.status) }
            assertTrue("206 resume should succeed, got $res", res.isSuccess)
            assertEquals("bytes=500-", server.lastRangeHeader)
            val completed = res.getOrThrow()
            assertEquals(fullPayload.size.toLong(), completed.length())
            assertTrue(completed.readBytes().contentEquals(fullPayload))
            assertFalse(resumeFile.exists())
            assertEquals(DownloadStatus.COMPLETED, statuses.last())
        } finally {
            server.close()
        }
    }

    // =========================================================================
    // SLICE 3: Agent Plan Queue, Budget & Recovery
    // =========================================================================

    @Test
    fun slice3_agentBudgetConstantsAnd40ElementsInside2400CharCap() {
        assertEquals(320, AgentOrchestrator.AGENT_MAX_TOKENS)
        assertEquals(2400, AgentOrchestrator.PROMPT_CHAR_CAP)
        assertEquals(4, AgentOrchestrator.MAX_RECOVERY_RETRIES)
        assertEquals(40, TreeCompressor.MAX_AGENT_ELEMENTS)

        val elements = (1..45).map { idx ->
            CompressedUiElement(
                index = idx,
                className = "Button",
                label = "ActionItem$idx",
                centerX = 100,
                centerY = 100 * idx,
                isClickable = true,
                isEditable = false,
                isScrollable = false,
                isCheckable = false,
                canScrollForward = false,
                canScrollBackward = false
            )
        }
        val snapshot = TreeCompressor.compressElementsForAgent(elements)
        assertEquals(40, snapshot.nodeMap.size)

        val prompt = PromptFormatter.buildCompactAgentPrompt(
            userGoal = "Open Settings and enable Wi-Fi",
            foregroundPkg = "com.android.settings",
            compactScreen = snapshot.promptText
        )
        assertTrue("Prompt length ${prompt.length} must fit within 2400 chars", prompt.length <= 2400)
        assertTrue("Prompt should include elements beyond 14 (e.g., 20:ActionItem20)", prompt.contains("20:ActionItem20"))
    }

    @Test
    fun slice3_multiStepPlanQueuesSequentiallyAndRepromptsOnDivergence() {
        val deciderPrompts = mutableListOf<String>()
        val executedTargets = mutableListOf<String?>()
        var obsStep = 0
        var deciderCall = 0

        val orchestrator = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.SILENT
            },
            observer = ScreenObserver {
                obsStep++
                ScreenObservation(
                    packageName = "com.example.app",
                    elements = listOf("[1] b:First", "[2] b:Second", "[3] b:Fallback"),
                    signatureHash = "sig_$obsStep"
                )
            },
            verifiedPerformer = { cmd, _ ->
                executedTargets.add(cmd.target)
                if (cmd.target == "#2") {
                    // Screen diverges / target missing on step 2 -> must clear queue & re-prompt!
                    ActionExecutionResult.TargetNotFound("#2")
                } else {
                    ActionExecutionResult.Success("ok ${cmd.target}", verified = true)
                }
            },
            customDecider = { prompt ->
                deciderPrompts.add(prompt)
                deciderCall++
                when (deciderCall) {
                    1 -> """{"steps":[{"action":"ui_click","target":"#1","platform":"android","confidence":0.9},{"action":"ui_click","target":"#2","platform":"android","confidence":0.9},{"action":"ui_click","target":"#3","platform":"android","confidence":0.9}]}"""
                    else -> """{"action":"done","target":"recovered after divergence","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )

        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Run multi-step plan") { events.add(it) }

        // Step 1 executes #1, Step 2 dequeues #2 (without calling LLM!) and fails -> clears #3 and re-prompts LLM on Step 3
        assertEquals(listOf("#1", "#2"), executedTargets)
        assertEquals(2, deciderPrompts.size)
        assertTrue("Re-prompt must include failure context", deciderPrompts[1].contains("TargetNotFound"))
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun slice3_inLoopJsonRepairAnd4RotatingRecoveryRetries() {
        val deciderPrompts = mutableListOf<String>()
        val attemptedTargets = mutableListOf<String?>()
        var callCount = 0
        val orchestrator = AgentOrchestrator(
            settings = AppSettings().apply {
                language = "en"
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.SILENT
            },
            observer = ScreenObserver {
                ScreenObservation("com.example.app", listOf("[9] b:Btn A", "[10] b:Btn B", "[11] b:Btn C", "[12] b:Btn D"),
                    signatureHash = "static_sig", indexedTargets = setOf(9, 10, 11, 12), clickableTargets = setOf(9, 10, 11, 12))
            },
            verifiedPerformer = { command, _ ->
                attemptedTargets.add(command.target)
                ActionExecutionResult.TargetNotFound(command.target.orEmpty())
            },
            customDecider = { prompt ->
                deciderPrompts.add(prompt)
                callCount++
                if (callCount == 1) {
                    // Malformed JSON on first call -> triggers 1 in-loop JSON repair retry
                    "{bad json without closing"
                } else {
                    // Four distinct targets exhaust the ordinary recovery budget;
                    // an identical rejected action now stops before another dispatch.
                    """{"action":"ui_click","target":"#${callCount + 7}","platform":"android","confidence":0.8}"""
                }
            },
            settleDelayMs = 0L
        )

        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Click missing button") { events.add(it) }

        // Malformed initial call + repair + three distinct recovery choices.
        assertEquals(5, deciderPrompts.size)
        assertEquals(listOf("#9", "#10", "#11", "#12"), attemptedTargets)
        val repairNote = "\nPrevious output was invalid. Respond ONLY with one valid ActionCommand JSON."
        val assistantBoundary = "<|im_end|>\n<|im_start|>assistant"
        assertTrue("Repair must append the fixed instruction inside the user role",
            deciderPrompts[1].contains(repairNote + assistantBoundary))
        assertEquals("Repair must preserve the original prompt and offered target IDs",
            deciderPrompts[0], deciderPrompts[1].replaceFirst(repairNote + assistantBoundary, assistantBoundary))
        assertFalse("Repair must not inject malformed model output",
            deciderPrompts[1].contains("{bad json without closing"))
        for (retry in 1..3) assertTrue(deciderPrompts[retry + 1].contains("Recovery $retry"))
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        val failure = events.filterIsInstance<AgentTraceEvent.Failed>().single()
        assertEquals(4, failure.step)
        assertTrue(failure.message.contains("bounded recovery without verified progress"))
    }

    // =========================================================================
    // SLICE 4: Arabic Language Mirror, System Prompt & Thinking Leak
    // =========================================================================

    @Test
    fun slice4_emptySystemPromptRestoresDefaultWithLanguageMirroring() {
        val settings = AppSettings()
        settings.chatSystemPrompt = "   \n\t  "
        assertEquals(AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT, settings.chatSystemPrompt)
        assertTrue(
            "Default system prompt must enforce Arabic/English mirroring",
            settings.chatSystemPrompt.contains("Reply in Arabic for Arabic prompts, English for English prompts")
        )
        assertTrue(
            "Default system prompt must forbid echoing user question",
            settings.chatSystemPrompt.contains("never echo the user's question")
        )

        val prompt = PromptFormatter.buildMultiTurnChatMLPrompt(
            systemPrompt = "   ",
            history = emptyList(),
            currentUserQuery = "ما هي عاصمة مصر؟",
            enableThinking = false
        )
        assertTrue(
            "buildMultiTurnChatMLPrompt must inject default system prompt when blank",
            prompt.contains(AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT)
        )
    }

    @Test
    fun slice4_unlimitedMaxTokensUsesSafeMobileCap2048() {
        assertEquals(2048, com.silentexec.android.nlp.OnDeviceLlamaEngine.resolveChatMaxTokens(0))
        assertEquals(2048, com.silentexec.android.nlp.OnDeviceLlamaEngine.resolveChatMaxTokens(-1))
        assertEquals(512, com.silentexec.android.nlp.OnDeviceLlamaEngine.resolveChatMaxTokens(512))
    }

    @Test
    fun slice4_thinkingOffFiltersUntaggedEnglishMonologueFromArabicAnswer() {
        val leaked = "The user asks what the capital of Egypt is. Let me craft a clear Arabic answer. Thus I should respond concisely.\nالقاهرة هي عاصمة مصر."
        val state = ThinkStreamParser.parse(leaked, stripUntaggedMonologue = true)
        assertEquals("القاهرة هي عاصمة مصر.", state.answerContent.trim())

        val parser = ThinkStreamParser(stripUntaggedMonologue = true)
        parser.feed("Let me craft a response. ")
        val midState = parser.feed("Thus I should reply in Arabic.\nمرحباً بك!")
        assertEquals("مرحباً بك!", midState.answerContent.trim())
    }

    private class LocalByteServer(
        private val socket: ServerSocket,
        private val payload: ByteArray,
        private val eTag: String
    ) : AutoCloseable {
        val port: Int = socket.localPort
        @Volatile var lastRangeHeader: String? = null
        private val running = AtomicBoolean(true)
        private val worker = Thread {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try {
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val requestLine = reader.readLine() ?: ""
                    val method = requestLine.substringBefore(" ")
                    var rangeHeader: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = line.substringAfter(":").trim()
                        }
                    }
                    val out = client.getOutputStream()
                    if (method == "HEAD") {
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nETag: $eTag\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.flush()
                    } else if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                        lastRangeHeader = rangeHeader
                        val offset = rangeHeader.removePrefix("bytes=").substringBefore("-").toIntOrNull() ?: 0
                        val slice = payload.copyOfRange(offset, payload.size)
                        val hdr = "HTTP/1.1 206 Partial Content\r\nContent-Length: ${slice.size}\r\nContent-Range: bytes $offset-${payload.size - 1}/${payload.size}\r\nETag: $eTag\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.write(slice)
                        out.flush()
                    } else {
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nETag: $eTag\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.write(payload)
                        out.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { client.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            runCatching { worker.join(500) }
        }
    }

    private fun startLocalByteServer(payload: ByteArray, eTag: String): LocalByteServer {
        return LocalByteServer(ServerSocket(0), payload, eTag)
    }
}
