package com.silentexec.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Actual installed debug app and actual localhost HTTP. No real provider, key or user data. */
class ProviderActivationUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun discoveryAndTestDoNotActivateUnavailableModelThenValidChatActivates() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerAcceptance") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(
            AppSettings.KEY_PROVIDER_PRESET, AppSettings.KEY_OPENAI_API_BASE,
            AppSettings.KEY_OPENAI_API_MODEL, AppSettings.KEY_OPENAI_API_KEY,
            AppSettings.KEY_INFERENCE_SOURCE, AppSettings.KEY_ONBOARDING_READINESS_SHOWN,
            AppSettings.KEY_ACTIVE_MODEL_FILE, AppSettings.KEY_CLOUD_VERIFIED_PRESET,
            AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT
        )
        val saved = keys.associateWith { prefs.all[it] }
        val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val modelIds = (1..35).map { String.format(Locale.ROOT, "fixture-%02d", it) }
        check(modelIds.first() == "fixture-01" && modelIds.last() == "fixture-35")
        val discovered = """{"data":[${modelIds.joinToString(",") { """{"id":"$it"}""" }}]}"""
        val completedRequests = AtomicInteger()
        val exchange = FutureTask(Callable {
            socket.soTimeout = 90_000
            val requests = mutableListOf<String>()
            repeat(3) { step ->
                socket.accept().use { connection ->
                    connection.soTimeout = 5000
                    val input = DataInputStream(connection.getInputStream().buffered())
                    @Suppress("DEPRECATION")
                    fun line() = input.readLine() ?: error("Unexpected HTTP EOF")
                    val first = line()
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        check(headers.size < 128 && header.length <= 8192)
                        val colon = header.indexOf(':')
                        check(colon > 0)
                        val name = header.substring(0, colon).lowercase(Locale.ROOT)
                        check(name != "authorization")
                        check(headers.put(name, header.substring(colon + 1).trim()) == null)
                    }
                    val body = input.readFixtureBody(headers).toString(Charsets.UTF_8)
                    requests.add("$first\n$body")
                    val (status, mime, response) = when (step) {
                        0 -> {
                            check(first.startsWith("GET /v1/models "))
                            Triple("200 OK", "application/json", discovered)
                        }
                        1 -> {
                            check(first.startsWith("POST /v1/chat/completions "))
                            check(org.json.JSONObject(body).getString("model") == "fixture-35")
                            check(org.json.JSONObject(body).getBoolean("stream"))
                            Triple("404 Not Found", "application/json", """{"error":{"message":"fixture-private-error"}}""")
                        }
                        else -> {
                            check(first.startsWith("POST /v1/chat/completions "))
                            check(org.json.JSONObject(body).getString("model") == "fixture-01")
                            check(org.json.JSONObject(body).getBoolean("stream"))
                            Triple("200 OK", "text/event-stream",
                                "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n\n")
                        }
                    }
                    val payload = response.toByteArray(Charsets.UTF_8)
                    connection.getOutputStream().apply {
                        write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\n" +
                            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        write(payload)
                        flush()
                    }
                    completedRequests.incrementAndGet()
                }
            }
            requests.size
        })
        Thread(exchange, "provider-activation-test-fixture").apply { isDaemon = true; start() }
        var activity: MainActivity? = null
        try {
            // Synthetic legacy config has no previously verified receipt.
            assertTrue(prefs.edit().remove(AppSettings.KEY_CLOUD_VERIFIED_PRESET).remove(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT).commit())
            settings.openAiApiBase = "https://fixture.invalid/v1"
            settings.openAiApiModel = "legacy-unverified-fixture"
            settings.openAiApiKey = ""
            settings.providerPreset = "LOCAL_GGUF"
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = ""
            settings.onboardingReadinessShown = true
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = launched
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.activeTab = AgentTab.CHAT
                vm.uiState.showPermissionsHub = false
                vm.uiState.isArabic = false
            }
            fun control(tag: String) = compose.onNodeWithTag(tag).performScrollTo()
            fun checkedFixtureProgress(): Int {
                // Surface failed request assertions as their own failure rather
                // than hiding them in a UI waitUntil timeout.
                if (exchange.isDone) exchange.get(0, TimeUnit.MILLISECONDS)
                return completedRequests.get()
            }
            // Open the real Chat header switcher. It must not activate a legacy draft.
            compose.onNodeWithText("Local GGUF").performClick()
            compose.onNodeWithTag("engine_cloud_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.activeTab == AgentTab.MODELS }
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            assertEquals("legacy-unverified-fixture", settings.openAiApiModel)

            compose.onNodeWithTag("models_screen_list").performScrollToKey("cloud_provider")
            control("provider_picker").performClick()
            compose.onNodeWithTag("provider_option_OLLAMA").performClick()
            control("provider_base_url").performTextReplacement("http://127.0.0.1:${socket.localPort}/v1")
            assertEquals("", vm.uiState.apiModel)
            control("provider_activate").assertIsNotEnabled()
            control("provider_discover").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) {
                checkedFixtureProgress()
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_search"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("provider_model_search").performTextInput("fixture-35")
            compose.onNodeWithTag("provider_model_option_fixture-35").performClick()
            assertEquals("fixture-35", vm.uiState.apiModel)
            control("provider_test").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) {
                checkedFixtureProgress()
                !vm.uiState.isTestingConnection && vm.uiState.connectionTestMessage != null
            }
            compose.waitUntil(timeoutMillis = 2_000) { checkedFixtureProgress() >= 2 }
            assertEquals(2, checkedFixtureProgress())
            assertTrue("Expected exact HTTP 404 result: ${vm.uiState.connectionTestMessage}",
                vm.uiState.connectionTestMessage?.contains("HTTP 404") == true)
            assertFalse(vm.uiState.connectionTestMessage.orEmpty().contains("fixture-private-error"))
            control("provider_activate").assertIsNotEnabled()
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)

            control("provider_model_id").performTextReplacement("fixture-01")
            control("provider_activate").assertIsNotEnabled()
            control("provider_test").performClick()
            compose.waitUntil(timeoutMillis = 12_000) {
                checkedFixtureProgress()
                !vm.uiState.isTestingConnection && vm.uiState.connectionTestMessage != null
            }
            compose.waitUntil(timeoutMillis = 2_000) { checkedFixtureProgress() >= 3 }
            assertEquals(3, checkedFixtureProgress())
            assertTrue("Expected successful SSE verification: ${vm.uiState.connectionTestMessage}",
                vm.uiState.canActivateProvider)
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            control("provider_activate").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertEquals("http://127.0.0.1:${socket.localPort}/v1", settings.openAiApiBase)
            assertTrue(settings.hasVerifiedCloudConfig())
            assertEquals(3, exchange.get(8, TimeUnit.SECONDS))
            inst.sendStatus(2, Bundle().apply { putString("provider_fixture_phase", "http_404_sse_activation_receipt_verified") })
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_HTTP_DISCOVERY_35_404_DENIED_SSE_ACTIVATED_RECEIPT_VERIFIED")

            // The app deliberately removes bottom navigation while the IME is
            // visible. Dismiss it via the system IME controller, after
            // observing its actual window inset, rather than a blind Back.
            inst.runOnMainSync {
                val decor = launched.window.decorView
                val ime = ViewCompat.getRootWindowInsets(decor)
                    ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                if (ime > 0) {
                    inst.sendStatus(2, Bundle().apply { putString("provider_fixture_phase", "ime_present_before_navigation") })
                    android.util.Log.i("ProviderActivationFixture", "PROVIDER_IME_PRESENT_BEFORE_NAVIGATION")
                    WindowCompat.getInsetsController(launched.window, decor).hide(WindowInsetsCompat.Type.ime())
                } else {
                    inst.sendStatus(2, Bundle().apply { putString("provider_fixture_phase", "ime_zero_or_unknown_before_navigation") })
                    android.util.Log.i("ProviderActivationFixture", "PROVIDER_IME_ZERO_OR_UNKNOWN_BEFORE_NAVIGATION")
                }
            }
            compose.waitUntil(timeoutMillis = 12_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("silentexec_nav_chat"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            // The actual Chat switcher now restores the already verified exact stored config.
            compose.onNodeWithTag("silentexec_nav_chat").assertIsDisplayed().performClick()
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.activeTab == AgentTab.CHAT }
            compose.onNodeWithText("OLLAMA · fixture-01").performClick()
            compose.onNodeWithTag("engine_local_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OFFLINE }
            compose.onNodeWithText("Local GGUF").performClick()
            compose.onNodeWithTag("engine_cloud_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertTrue(settings.hasVerifiedCloudConfig())
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_UI_DISCOVERY_35_404_DENIED_SSE_VERIFIED_ACTIVATED")
        } finally {
            activity?.let { inst.runOnMainSync { it.finish() } }
            socket.close()
            exchange.cancel(true)
            val restore = prefs.edit()
            saved.forEach { (key, value) ->
                when (value) {
                    null -> restore.remove(key)
                    is String -> restore.putString(key, value)
                    is Boolean -> restore.putBoolean(key, value)
                    else -> error("Unexpected stored preference type")
                }
            }
            assertTrue(restore.commit())
        }
    }
    @Test fun androidKeyStoreRoundTripAndMissingReceiptDoesNotModifyLegacyStorage() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerAcceptance") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = AppSettings(context)
        val prefs = context.getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val keys = listOf(
            AppSettings.KEY_PROVIDER_PRESET, AppSettings.KEY_OPENAI_API_BASE,
            AppSettings.KEY_OPENAI_API_MODEL, AppSettings.KEY_OPENAI_API_KEY,
            AppSettings.KEY_INFERENCE_SOURCE, AppSettings.KEY_CLOUD_VERIFIED_PRESET,
            AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT
        )
        val before = keys.associateWith { prefs.getString(it, null) }
        try {
            val legacy = "synthetic-legacy-fixture-key"
            assertTrue(prefs.edit()
                .putString(AppSettings.KEY_PROVIDER_PRESET, "GEMINI")
                .putString(AppSettings.KEY_OPENAI_API_BASE, "https://legacy.fixture.invalid/v1")
                .putString(AppSettings.KEY_OPENAI_API_MODEL, "legacy-fixture")
                .putString(AppSettings.KEY_OPENAI_API_KEY, legacy)
                .putString(AppSettings.KEY_INFERENCE_SOURCE, InferenceSource.OPENAI_COMPAT.name)
                .remove(AppSettings.KEY_CLOUD_VERIFIED_PRESET)
                .remove(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT)
                .commit())
            assertFalse(settings.activateVerifiedCloudConfig())
            assertEquals(InferenceSource.OPENAI_COMPAT, settings.inferenceSource)
            assertEquals(legacy, prefs.getString(AppSettings.KEY_OPENAI_API_KEY, ""))

            // Test the real AndroidKeyStore persistence boundary, never contact these fixture hosts.
            val key = "synthetic-key-for-android-keystore-fixture"
            assertTrue(settings.saveVerifiedCloudConfig(
                "GEMINI", "https://fixture.invalid/v1", "synthetic-model", key
            ).isSuccess)
            val ciphertext = checkNotNull(prefs.getString(AppSettings.KEY_OPENAI_API_KEY, null))
            assertTrue(ciphertext.startsWith("enc:v1:"))
            assertFalse(ciphertext.contains(key))
            assertEquals(key, settings.openAiApiKey)
            val receipt = checkNotNull(prefs.getString(AppSettings.KEY_CLOUD_VERIFICATION_RECEIPT, null))
            assertEquals(64, receipt.length)
            assertFalse(receipt.contains(key))
            assertTrue(settings.hasVerifiedCloudConfig())
            settings.inferenceSource = InferenceSource.OFFLINE
            assertTrue(settings.activateVerifiedCloudConfig())
            assertEquals(key, settings.openAiApiKey)

            // A ciphertext change, even outside the usual setters, invalidates exact receipt.
            assertTrue(prefs.edit().putString(AppSettings.KEY_OPENAI_API_KEY, legacy).commit())
            settings.inferenceSource = InferenceSource.OFFLINE
            assertFalse(settings.hasVerifiedCloudConfig())
            assertFalse(settings.activateVerifiedCloudConfig())
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            android.util.Log.i("ProviderActivationFixture", "PROVIDER_ANDROID_KEYSTORE_ROUNDTRIP_LEGACY_UNCHANGED_RECEIPT_REJECTS_EDIT")
        } finally {
            val restore = prefs.edit()
            before.forEach { (k, v) -> if (v == null) restore.remove(k) else restore.putString(k, v) }
            assertTrue(restore.commit())
        }
    }

    // Read only the bounded HTTP/1.1 framing used by these synthetic requests.
    // Android and host HTTP stacks may choose either fixed-length or chunked bodies.
    @Suppress("DEPRECATION")
    private fun DataInputStream.readFixtureBody(headers: Map<String, String>): ByteArray {
        val limit = 65_536
        val lengthHeader = headers["content-length"]
        val encoding = headers["transfer-encoding"]
        if (encoding == null) {
            val length = lengthHeader?.toInt() ?: 0
            check(length in 0..limit)
            return ByteArray(length).also { readFully(it) }
        }
        check(encoding.equals("chunked", ignoreCase = true) && lengthHeader == null)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val line = checkNotNull(readLine()) { "Missing chunk framing" }
            val size = line.substringBefore(';').trim().toInt(16)
            check(size in 0..(limit - output.size()))
            if (size == 0) {
                // Trailers are not expected from the fixture client.
                check(readLine() == "") { "Unexpected chunk trailer" }
                return output.toByteArray()
            }
            val bytes = ByteArray(size)
            readFully(bytes)
            output.write(bytes)
            check(readLine() == "") { "Missing chunk terminator" }
        }
    }
}
