package com.silentexec.android

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.SmartScrollLatch
import com.silentexec.android.ui.components.MarkdownParser
import com.silentexec.android.ui.components.MdSegment
import com.silentexec.android.ui.theme.DesignTokens
import com.silentexec.android.ui.theme.SilentExecThemeTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

class Queue2UiAndContextFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // SLICE 1: Streaming Auto-Scroll & Pixel-Offset SmartScrollLatch
    // =========================================================================

    @Test
    fun slice1_smartScrollLatchDisengagesOnUserDragBeyond80dpAndIgnoresProgrammaticScroll() {
        val latch = SmartScrollLatch(initialEngaged = true)
        val thresholdPx = 240 // e.g., 80dp at xhdpi/xxhdpi (3.0 density)

        // Programmatic scroll while streaming must NOT disengage auto-scroll even if distance > threshold
        latch.onScrollStateChanged(
            isScrollInProgress = true,
            isProgrammaticScroll = true,
            distanceFromBottomPx = 600,
            thresholdPx = thresholdPx
        )
        assertTrue("Programmatic scroll must not disengage latch", latch.isAutoScrollEngaged)

        // User drags up beyond 80dp threshold -> must immediately disengage
        latch.onScrollStateChanged(
            isScrollInProgress = true,
            isProgrammaticScroll = false,
            distanceFromBottomPx = 300,
            thresholdPx = thresholdPx
        )
        assertFalse("User drag beyond 80dp must disengage auto-scroll", latch.isAutoScrollEngaged)

        // User scrolls back within 80dp threshold -> re-engages
        latch.onScrollStateChanged(
            isScrollInProgress = false,
            isProgrammaticScroll = false,
            distanceFromBottomPx = 120,
            thresholdPx = thresholdPx
        )
        assertTrue("Returning within 80dp of bottom must re-engage auto-scroll", latch.isAutoScrollEngaged)

        // Tapping jump-to-latest re-engages immediately
        latch.onScrollStateChanged(
            isScrollInProgress = true,
            isProgrammaticScroll = false,
            distanceFromBottomPx = 500,
            thresholdPx = thresholdPx
        )
        assertFalse(latch.isAutoScrollEngaged)
        latch.onJumpToLatest()
        assertTrue(latch.isAutoScrollEngaged)
    }

    // =========================================================================
    // SLICE 2: Markdown Table Split-Safety, Memoization & Rich Inline
    // =========================================================================

    @Test
    fun slice2_streamingSplitNeverSplitsActiveMarkdownTableOrUnclosedFence() {
        val withActiveTable = "Intro paragraph.\n\n| Col A | Col B |\n| --- | --- |\n| 1 | 2 |"
        val split1 = MarkdownParser.findSafeStreamingSplitIndex(withActiveTable)
        val committed1 = if (split1 > 0) withActiveTable.substring(0, split1) else ""
        val tail1 = if (split1 > 0) withActiveTable.substring(split1 + 2) else withActiveTable
        assertEquals("Intro paragraph.", committed1)
        assertTrue("Active table must stay intact in live tail", tail1.contains("| Col A | Col B |") && tail1.contains("| --- | --- |"))

        // If header and separator have a blank line or incomplete table at end, never split between header and separator
        val headerOnly = "Intro.\n\n| H1 | H2 |\n\n| --- | --- |"
        val splitHeader = MarkdownParser.findSafeStreamingSplitIndex(headerOnly)
        val tailHeader = if (splitHeader > 0) headerOnly.substring(splitHeader + 2) else headerOnly
        assertTrue("Must not split between table header and separator", tailHeader.contains("| H1 | H2 |"))

        // Once a blank line follows the completed table, it can be committed cleanly
        val completedTable = "Intro.\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\nNext paragraph"
        val split2 = MarkdownParser.findSafeStreamingSplitIndex(completedTable)
        assertTrue(split2 > 0)
        val committed2 = completedTable.substring(0, split2)
        val segs = MarkdownParser.splitMarkdownBlocks(committed2)
        assertTrue("Committed block must contain complete TableBlock", segs.any { it is MdSegment.TableBlock })
    }

    @Test
    fun slice2_markdownParsesBlockquotesAndContentHashMemoKeyChangesOnEqualLengthEdits() {
        val md = """
            > Quoted insight line 1
            > Quoted insight line 2
            
            1. First item
            2. Second item
        """.trimIndent()
        val segs = MarkdownParser.splitMarkdownBlocks(md)
        assertTrue("Expected BlockquoteBlock in $segs", segs.any { it is MdSegment.BlockquoteBlock })

        val keyA = MarkdownParser.buildMemoKey("msg1", "abcd", isComplete = false)
        val keyB = MarkdownParser.buildMemoKey("msg1", "abce", isComplete = false)
        val keyComplete = MarkdownParser.buildMemoKey("msg1", "abce", isComplete = true)
        assertFalse("Equal-length different content must produce different memo keys", keyA == keyB)
        assertFalse("Streaming vs complete must produce different memo keys", keyB == keyComplete)
    }

    // =========================================================================
    // SLICE 3: Light/Dark Theme Contrast, Semantic Tokens & Bottom Nav Height
    // =========================================================================

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = fg.luminance().toDouble()
        val l2 = bg.luminance().toDouble()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @Test
    fun slice3_enabledFormOutlinesContrastWithActualFormSurfaces() {
        val light = SilentExecThemeTokens.lightColorScheme()
        val dark = SilentExecThemeTokens.darkColorScheme()

        // These are the observed skill-dialog background colors from the
        // actual proof, in addition to the current theme's surface roles.
        for ((name, scheme, sampledDialog) in listOf(
            Triple("Light", light, Color(0xFFE4E7EF)),
            Triple("Dark", dark, Color(0xFF1D2330))
        )) {
            val outline = DesignTokens.formFieldOutlineColor(scheme)
            assertEquals("Use the opaque secondary foreground role for forms",
                scheme.onSurfaceVariant, outline)
            assertEquals(1f, outline.alpha, 0f)
            val focusedOutline = DesignTokens.focusedFormFieldOutlineColor(scheme)
            assertEquals(scheme.primary, focusedOutline)
            assertEquals(1f, focusedOutline.alpha, 0f)
            val adjacentSurfaces = mapOf(
                "background" to scheme.background,
                "surface" to scheme.surface,
                "surfaceVariant" to scheme.surfaceVariant,
                "surfaceContainerLow" to scheme.surfaceContainerLow,
                "surfaceContainer" to scheme.surfaceContainer,
                "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                "sampled dialog" to sampledDialog
            )
            for ((surfaceName, surface) in adjacentSurfaces) {
                val ratio = contrastRatio(outline, surface)
                assertTrue("$name enabled unfocused form border / $surfaceName must be >= 3:1; was $ratio",
                    ratio >= 3.0)
                val focusedRatio = contrastRatio(focusedOutline, surface)
                assertTrue("$name focused form border / $surfaceName must be >= 3:1; was $focusedRatio",
                    focusedRatio >= 3.0)
            }
        }
    }

    @Test
    fun slice3_lightAndDarkColorSchemesMeetWcag45ContrastAndCompactNavMinimum() {
        val light = SilentExecThemeTokens.lightColorScheme()
        val dark = SilentExecThemeTokens.darkColorScheme()

        assertTrue("Light background must be bright", light.background.luminance() > 0.5f)
        assertTrue("Dark background must be dark", dark.background.luminance() < 0.1f)

        assertTrue("Light onBackground/background >= 4.5:1", contrastRatio(light.onBackground, light.background) >= 4.5)
        assertTrue("Light onSurface/surface >= 4.5:1", contrastRatio(light.onSurface, light.surface) >= 4.5)
        assertTrue("Light onSurfaceVariant/surfaceVariant >= 4.5:1", contrastRatio(light.onSurfaceVariant, light.surfaceVariant) >= 4.5)
        assertTrue("Light onPrimary/primary >= 4.5:1", contrastRatio(light.onPrimary, light.primary) >= 4.5)

        assertTrue("Dark onBackground/background >= 4.5:1", contrastRatio(dark.onBackground, dark.background) >= 4.5)
        assertTrue("Dark onSurface/surface >= 4.5:1", contrastRatio(dark.onSurface, dark.surface) >= 4.5)
        assertTrue("Dark onSurfaceVariant/surfaceVariant >= 4.5:1", contrastRatio(dark.onSurfaceVariant, dark.surfaceVariant) >= 4.5)

        // This is a minimum visual content height, not a fixed height; actual
        // labelled bounds, font growth and clickability are tested on the emulator.
        assertEquals("Compact navigation baseline must be 56dp", 56.dp, DesignTokens.BottomNavHeight)
        assertTrue("Minimum interactive target must be at least 48dp", DesignTokens.MinimumTouchTarget >= 48.dp)
        assertTrue("Navigation content must not be smaller than the touch target",
            DesignTokens.BottomNavHeight >= DesignTokens.MinimumTouchTarget)
    }

    @Test
    fun slice3_chatScreenUsesNoHardcodedDarkHexOrDarkGlassCard() {
        val candidates = listOf(
            File("src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt"),
            File("app/src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate ChatScreen.kt")
        val src = file.readText()
        val forbidden = listOf("0xFF0E141F", "0xFF10131C", "0xFF1B273B", "0xFF243045", "0xFF1E293B", "DesignTokens.GlassCard")
        for (token in forbidden) {
            assertFalse("ChatScreen.kt must not contain hardcoded dark token '$token'", src.contains(token))
        }
    }

    // =========================================================================
    // SLICE 4: Honest Context Policy (GGUF Metadata, No Drift, Agent Restore)
    // =========================================================================

    @Test
    fun slice4_readsRealGgufMetadataForKvEstimationAndRestoresChatContextAfterAgent() {
        val ggufFile = tempFolder.newFile("test_model.gguf")
        writeSyntheticGgufV3(ggufFile, nLayer = 32, nHeadKv = 4, headDim = 128)

        val meta = OnDeviceLlamaEngine.readGgufKvMetadata(ggufFile)
        assertEquals(32, meta?.nLayer)
        assertEquals(4, meta?.nHeadKv)
        assertEquals(128, meta?.headDim)

        val engine = OnDeviceLlamaEngine(context = null)
        engine.setModelFile(ggufFile, threads = 4)
        engine.reloadContextConfig(16384, KvCacheQuant.Q8_0)
        assertEquals(16384, engine.configuredContextSize)
        assertEquals(16384, engine.activeRuntimeCtx)

        // Agent temporarily drops activeRuntimeCtx to 4096 without overwriting configuredContextSize
        assertFalse("An unloaded planned cap is not Agent admission", engine.ensureAgentContext4K())
        assertEquals(16384, engine.configuredContextSize)
        assertEquals(4096, engine.activeRuntimeCtx)

        // A no-fit RAM failure leaves the request pending; a later Chat retry
        // reconciles it instead of treating the smaller Agent state as restored.
        assertFalse(engine.restoreChatContextAfterAgent { requested, _ ->
            assertEquals(16384, requested)
            Result.failure(IllegalStateException("Synthetic no-fit RAM"))
        })
        assertEquals(4096, engine.activeRuntimeCtx)
        assertEquals(16384, engine.configuredContextSize)
        assertTrue(engine.restoreChatContextAfterAgent())
        assertEquals(16384, engine.configuredContextSize)
        assertEquals(16384, engine.activeRuntimeCtx)

        // KV estimate uses 32 * 4 * 128 (16384 per layer-head-dim) * 2 * 1.0 bytes = 32768 B/token -> 512 MB at 16384 ctx
        val estMb = engine.estimateKvCacheRamMb(16384, KvCacheQuant.Q8_0)
        assertEquals(512L, estMb)
    }

    @Test
    fun agentCapRequiresVerifiedNativeContextAndPreservesChatRestore() {
        val engine = OnDeviceLlamaEngine(context = null)
        engine.configuredContextSize = 8192
        engine.activeRuntimeCtx = 8192
        var actual: Int? = 8192
        // Without a configured file, a larger native context cannot be capped.
        assertFalse(engine.ensureAgentContext4K({ true }, { actual }) { error("No configured model") })
        assertEquals(8192, engine.activeRuntimeCtx)
        val file = tempFolder.newFile("agent-cap.gguf")
        writeSyntheticGgufV3(file, nLayer = 32, nHeadKv = 4, headDim = 128)
        engine.setModelFile(file, threads = 4)
        assertFalse(engine.ensureAgentContext4K({ true }, { actual }) { false })
        assertEquals(8192, engine.activeRuntimeCtx)
        assertFalse(engine.ensureAgentContext4K({ true }, { actual }) { throw IllegalStateException("Synthetic reload failure") })
        assertFalse(engine.ensureAgentContext4K({ true }, { actual }) { true })
        assertEquals(8192, engine.activeRuntimeCtx)
        assertFalse(engine.ensureAgentContext4K({ true }, { actual }) { actual = null; true })
        actual = 4096
        // Already within cap: do not reload or reduce an existing context.
        assertTrue(engine.ensureAgentContext4K({ true }, { actual }) { error("Unnecessary reload") })
        assertEquals(4096, engine.activeRuntimeCtx)
        actual = 8192
        assertTrue(engine.ensureAgentContext4K({ true }, { actual }) { actual = 2048; true })
        assertEquals(2048, engine.activeRuntimeCtx)
        assertEquals(8192, engine.configuredContextSize)
        assertFalse(engine.restoreChatContextAfterAgent { requested, _ ->
            assertEquals(8192, requested)
            Result.failure(IllegalStateException("Synthetic restore failure"))
        })
        assertTrue(engine.restoreChatContextAfterAgent())
        assertEquals(8192, engine.configuredContextSize)
        assertEquals(8192, engine.activeRuntimeCtx)
    }

    @Test
    fun agentOrchestratorStopsBeforePlanningWhenNativeCapUnavailable() {
        for (wrapper in listOf(false, true)) {
            val engine = OnDeviceLlamaEngine(context = null)
            engine.configuredContextSize = 8192
            engine.activeRuntimeCtx = 8192
            val events = mutableListOf<com.silentexec.android.exec.AgentTraceEvent>()
            val settings = com.silentexec.android.core.AppSettings().apply {
                inferenceSource = com.silentexec.android.core.InferenceSource.OFFLINE
            }
            com.silentexec.android.exec.AgentOrchestrator(
                settings = settings,
                llamaEngine = engine.takeUnless { wrapper },
                runtimeEngine = if (wrapper) com.silentexec.android.nlp.LlamaCppRuntime(engine) else null,
                observer = com.silentexec.android.exec.ScreenObserver { error("No observation before native admission") },
                customDecider = { error("No generation before native admission") }
            ).run("Synthetic local model action") { events.add(it) }
            assertEquals(2, events.size)
            assertTrue(events.first() is com.silentexec.android.exec.AgentTraceEvent.Started)
            assertTrue(events.last() is com.silentexec.android.exec.AgentTraceEvent.Failed)
            assertTrue(engine.restoreChatContextAfterAgent())
            assertEquals(8192, engine.configuredContextSize)
        }
    }

    private fun writeSyntheticGgufV3(file: File, nLayer: Int, nHeadKv: Int, headDim: Int) {
        val baos = ByteArrayOutputStream()
        fun putIntLE(v: Int) {
            baos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }
        fun putLongLE(v: Long) {
            baos.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        }
        fun putGgufStr(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            putLongLE(bytes.size.toLong())
            baos.write(bytes)
        }
        // Magic "GGUF", version 3, tensorCount 0, kvCount 3
        baos.write("GGUF".toByteArray(Charsets.US_ASCII))
        putIntLE(3)
        putLongLE(0L)
        putLongLE(3L)
        // GGUF_TYPE_UINT32 = 4
        putGgufStr("qwen3.block_count"); putIntLE(4); putIntLE(nLayer)
        putGgufStr("qwen3.attention.head_count_kv"); putIntLE(4); putIntLE(nHeadKv)
        putGgufStr("qwen3.attention.key_length"); putIntLE(4); putIntLE(headDim)
        file.writeBytes(baos.toByteArray())
    }
}
