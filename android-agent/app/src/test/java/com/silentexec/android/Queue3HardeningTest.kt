package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.net.LanBridgeClient
import com.silentexec.android.ui.DebouncedSessionSaver
import com.silentexec.android.voice.VoiceController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class Queue3HardeningTest {

    // =========================================================================
    // SLICE 1: Cold Startup, Debounced Persistence & Idle Animation Pause
    // =========================================================================

    @Test
    fun slice1_applicationOnCreateDefersPdfBoxAndSkillRegistryInit() {
        val candidates = listOf(
            File("src/main/java/com/silentexec/android/SilentExecApplication.kt"),
            File("app/src/main/java/com/silentexec/android/SilentExecApplication.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/SilentExecApplication.kt")
        )
        val appFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate SilentExecApplication.kt")
        val src = appFile.readText()
        assertFalse("Application.onCreate must not call PDFBoxResourceLoader.init", src.contains("PDFBoxResourceLoader.init"))
        assertFalse("Application.onCreate must not call SkillRegistry.init", src.contains("SkillRegistry.init"))
    }

    @Test
    fun slice1_debouncedSessionSaverCoalescesRapidWritesAndFlushesOnStop() {
        val writeCount = AtomicInteger(0)
        var lastWrittenCount = 0
        val saver = DebouncedSessionSaver<Int>(debounceMs = 150L) { count ->
            writeCount.incrementAndGet()
            lastWrittenCount = count
        }

        // Rapid bursts should coalesce into 1 write
        saver.schedule(1)
        saver.schedule(2)
        saver.schedule(3)
        Thread.sleep(250L)
        assertEquals(1, writeCount.get())
        assertEquals(3, lastWrittenCount)

        // Immediate async flush (e.g., onStop) writes pending state without waiting for debounce
        saver.schedule(4)
        saver.flushNow()
        Thread.sleep(100L)
        assertEquals(2, writeCount.get())
        assertEquals(4, lastWrittenCount)
        saver.shutdown()
    }

    @Test
    fun slice1_ambientRadialGlowIsStaticAndSkipsDrawingWhenIdle() {
        val candidates = listOf(
            File("src/main/java/com/silentexec/android/ui/components/AmbientEffects.kt"),
            File("app/src/main/java/com/silentexec/android/ui/components/AmbientEffects.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/components/AmbientEffects.kt")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate AmbientEffects.kt")
        val src = file.readText()
        val guardIdx = src.indexOf("if (!isActive) return")
        val canvasIdx = src.indexOf("Canvas(modifier")
        assertTrue("AmbientRadialGlow must skip drawing when idle", guardIdx in 1 until canvasIdx)
        assertFalse("AmbientRadialGlow must not run a continuous decoration timer even when active",
            src.contains("rememberInfiniteTransition"))
        assertFalse("Decorative press feedback must not consume the button's pointer input",
            src.contains("detectTapGestures") || src.contains("pointerInput"))
    }

    // =========================================================================
    // SLICE 2: Bilingual Voice Input & Output Polish
    // =========================================================================

    @Test
    fun slice2_voiceStripsMarkdownLatexAndDetectsArabicVsEnglishLocale() {
        val rawArabic = "<think>internal</think>\n### العنوان\n**مرحباً** بكم في `SilentExec`! \\[x^2 + y^2 = z^2\\]\n| A | B |\n|---|---|\n| 1 | 2 |"
        val cleanAr = VoiceController.stripMarkdownForSpeech(rawArabic)
        assertFalse("Must strip <think> block", cleanAr.contains("internal"))
        assertFalse("Must strip Markdown headings/bold/pipes", cleanAr.contains("#") || cleanAr.contains("**") || cleanAr.contains("|"))
        assertFalse("Must strip LaTeX brackets", cleanAr.contains("\\[") || cleanAr.contains("\\]"))
        assertEquals(Locale("ar").language, VoiceController.detectLocale(cleanAr).language)

        val cleanEn = VoiceController.stripMarkdownForSpeech("Hello **world** with `code` and \\(a + b\\)!")
        assertEquals("Hello world with code and a + b!", cleanEn)
        assertEquals(Locale.US.language, VoiceController.detectLocale(cleanEn).language)

        assertEquals(0f, VoiceController.normalizeRmsAmplitude(-5f), 0.001f)
        assertEquals(1f, VoiceController.normalizeRmsAmplitude(15f), 0.001f)
        assertTrue(VoiceController.normalizeRmsAmplitude(4f) in 0.45f..0.55f)
    }

    // =========================================================================
    // SLICE 3: Dead Code Removal & SensitiveScreenGuard / ScreenJournal Wiring
    // =========================================================================

    @Test
    fun slice3_deadLegacyXmlAndAdaptersRemovedAndSensitiveScreenPausesOrchestrator() {
        val deadFiles = listOf(
            "src/main/res/layout/activity_main.xml",
            "src/main/java/com/silentexec/android/ui/AgentStreamAdapter.kt",
            "src/main/java/com/silentexec/android/ui/ModelAdapter.kt",
            "src/main/java/com/silentexec/android/ui/StepTimelineAdapter.kt"
        )
        val base = listOf(File("."), File("app"), File("android-agent/app"))
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").exists() }
            ?: error("Could not locate android-agent/app root")
        for (rel in deadFiles) {
            assertFalse("Dead file must be deleted: $rel", File(base, rel).exists())
        }

        var actionExecuted = false
        val orchestrator = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.SILENT
            },
            observer = ScreenObserver {
                ScreenObservation(
                    packageName = "com.bank.app",
                    elements = listOf("1:Confirm Payment(btn)", "2:Card Number(input)"),
                    signatureHash = "pay_sig"
                )
            },
            verifiedPerformer = { _, _ ->
                actionExecuted = true
                ActionExecutionResult.Success("clicked", verified = true)
            },
            customDecider = {
                """{"action":"ui_click","target":"#1","platform":"android","confidence":0.95}"""
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Complete checkout") { events.add(it) }

        assertFalse("SensitiveScreenGuard must block execution on payment screen", actionExecuted)
        val failed = events.filterIsInstance<AgentTraceEvent.Failed>().lastOrNull()
        assertTrue("Expected Take-Over Failed event, got $events", failed != null && failed.message.contains("Take-over", ignoreCase = true))
    }

    // =========================================================================
    // SLICE 4: Security (DRY_RUN, PII Redaction), R8, Pinning & LICENSE
    // =========================================================================

    @Test
    fun slice4_lanBridgeRedactsPiiInExecuteRemoteAndBuildHardened() {
        val base = listOf(File("."), File("app"), File("android-agent/app"))
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").exists() }
            ?: error("Could not locate android-agent/app root")

        val gradleText = File(base, "build.gradle.kts").readText()
        assertTrue("Release build must enable R8 (isMinifyEnabled = true)", gradleText.contains("isMinifyEnabled = true"))
        val vc = Regex("versionCode\\s*=\\s*(\\d+)").find(gradleText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        assertTrue("versionCode must be >= 28, was $vc", vc >= 28)

        val cmakeText = File(base, "src/main/cpp/CMakeLists.txt").readText()
        assertTrue("CMakeLists.txt must pin llama.cpp to v1.1.1", cmakeText.contains("v1.1.1"))

        val repoRoot = base.parentFile?.parentFile
        if (repoRoot != null && File(repoRoot, "README.md").exists()) {
            val licenseFile = File(repoRoot, "LICENSE")
            assertTrue("Root MIT LICENSE file must exist", licenseFile.exists() && licenseFile.readText().contains("MIT License"))
        }

        // Verify LanBridgeClient.executeRemote redacts PII by default
        val server = java.net.ServerSocket(0)
        var capturedBody = ""
        val t = Thread {
            val sock = server.accept()
            sock.use {
                val reader = it.getInputStream().bufferedReader()
                var contentLen = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }
                val buf = CharArray(contentLen)
                reader.read(buf, 0, contentLen)
                capturedBody = String(buf)
                it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = LanBridgeClient()
            val res = client.executeRemote(
                host = "127.0.0.1",
                port = server.localPort,
                token = "tok",
                prompt = "Email john@example.com or call +1-555-123-4567"
            )
            assertTrue("executeRemote should succeed against local socket", res.isSuccess)
            assertFalse("Email PII must be redacted", capturedBody.contains("john@example.com"))
            assertFalse("Phone PII must be redacted", capturedBody.contains("555-123-4567"))
        } finally {
            runCatching { server.close() }
            runCatching { t.join(500) }
        }
    }
}
