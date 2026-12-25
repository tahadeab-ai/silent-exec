package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InMemorySharedPreferences
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.DebouncedSessionSaver
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class V660Queue2FixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun noReloadWhenActiveModelAndContextAlreadySatisfyTarget() {
        val modelA = File(tempFolder.root, "Qwen3.5-2B-Q4_K_M.gguf").apply { writeText("modelA") }
        val modelB = File(tempFolder.root, "LFM3-1.7B-Q4_K_M.gguf").apply { writeText("modelB") }

        assertTrue(
            "Same model, same ctx, same kvQuant while loaded should skip reload",
            OnDeviceLlamaEngine.shouldSkipReload(
                isCurrentlyLoaded = true,
                currentModelFile = modelA,
                targetModelFile = modelA,
                currentActiveCtx = 4096,
                targetCtx = 4096,
                currentKvQuant = KvCacheQuant.Q8_0,
                targetKvQuant = KvCacheQuant.Q8_0
            )
        )

        assertFalse(
            "Different model file must NOT skip reload",
            OnDeviceLlamaEngine.shouldSkipReload(
                isCurrentlyLoaded = true,
                currentModelFile = modelA,
                targetModelFile = modelB,
                currentActiveCtx = 4096,
                targetCtx = 4096,
                currentKvQuant = KvCacheQuant.Q8_0,
                targetKvQuant = KvCacheQuant.Q8_0
            )
        )

        assertFalse(
            "Different n_ctx must NOT skip reload",
            OnDeviceLlamaEngine.shouldSkipReload(
                isCurrentlyLoaded = true,
                currentModelFile = modelA,
                targetModelFile = modelA,
                currentActiveCtx = 4096,
                targetCtx = 8192,
                currentKvQuant = KvCacheQuant.Q8_0,
                targetKvQuant = KvCacheQuant.Q8_0
            )
        )
    }

    @Test
    fun kvCacheEstMb_usesActiveClampedContextSize() {
        val summary4k = PerformanceMetrics.formatSummary(
            contextSize = 4096,
            kvQuant = KvCacheQuant.Q8_0
        )
        assertTrue(
            "kvCacheEstMb should reflect clamped 4096 context (256.0MB), got:\n$summary4k",
            summary4k.contains("kvCacheEstMb: 256.0MB (Q8_0 @ 4096)")
        )
    }

    @Test
    fun nonBlockingIsLoaded_usesCachedAtomicFlagWithoutJniMutex() {
        val engine = OnDeviceLlamaEngine()
        assertFalse("Fresh engine must report isLoaded() == false", engine.isLoaded())
        assertEquals(4096, engine.getActiveContextSize())
    }

    @Test
    fun flushNow_runsAsynchronouslyOffCallerThread() {
        val callerThread = Thread.currentThread().name
        val writerThread = AtomicReference<String>()
        val latch = CountDownLatch(1)

        val saver = DebouncedSessionSaver<String>(debounceMs = 5_000L) {
            writerThread.set(Thread.currentThread().name)
            latch.countDown()
        }
        saver.schedule("snapshot-1")
        saver.flushNow()

        assertTrue("flushNow should execute writer asynchronously", latch.await(2, TimeUnit.SECONDS))
        assertNotEquals("flushNow must NOT block on caller/main thread", callerThread, writerThread.get())
        assertTrue(
            "flushNow should run on chat-session-saver background thread, got ${writerThread.get()}",
            writerThread.get()?.contains("chat-session-saver") == true
        )
    }

    @Test
    fun cloudApiKey_isNotStoredInPlaintextInSharedPreferences() {
        val prefs = InMemorySharedPreferences()
        val settings = AppSettings(injectedPrefs = prefs)
        val secretKey = "sk-test-secret-1234567890"
        settings.openAiApiKey = secretKey

        assertEquals(secretKey, settings.openAiApiKey)
        val rawStored = prefs.getString(AppSettings.KEY_OPENAI_API_KEY, "") ?: ""
        assertNotEquals("Raw API key must not be stored in plaintext", secretKey, rawStored)
        assertTrue("Stored key should carry encrypted prefix", rawStored.startsWith("enc:"))
    }

    @Test
    fun drawerFilter_runsViaViewModelStateFlow() {
        val vm = SilentExecSessionViewModel()
        val s1 = ChatSession(
            id = "s1",
            title = "Kotlin Coroutines",
            updatedAtMs = 1000L,
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Explain Flow"))
        )
        val s2 = ChatSession(
            id = "s2",
            title = "Grocery List",
            updatedAtMs = 2000L,
            messages = listOf(ChatMessage(role = ChatRole.USER, content = "Buy apples"))
        )
        vm.updateDrawerSessions(listOf(s1, s2), query = "coroutines")
        val result = runBlocking {
            withTimeout(5_000) {
                vm.drawerFilterState.first { it.query == "coroutines" && it.matches != null }
            }
        }
        assertEquals(listOf(s1, s2), result.source)
        assertEquals(listOf("s1"), checkNotNull(result.matches).map { it.id })
    }
}
