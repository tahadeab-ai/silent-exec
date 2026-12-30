package com.silentexec.android

import android.content.Context
import android.content.Intent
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
        val modelIds = (1..35).map { "fixture-%02d".format(it) }
        val discovered = """{"data":[${modelIds.joinToString(",") { """{"id":"$it"}""" }}]}"""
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
                    var length = 0
                    while (true) {
                        val header = line()
                        if (header.isEmpty()) break
                        check(!header.startsWith("Authorization:", ignoreCase = true))
                        if (header.startsWith("Content-Length:", ignoreCase = true)) {
                            length = header.substringAfter(':').trim().toInt()
                        }
                    }
                    check(length in 0..65536)
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    val body = bytes.toString(Charsets.UTF_8)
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
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("provider_model_search"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("provider_model_search").performTextInput("fixture-35")
            compose.onNodeWithTag("provider_model_option_fixture-35").performClick()
            control("provider_test").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) {
                !vm.uiState.isTestingConnection && vm.uiState.connectionTestMessage?.contains("HTTP 404") == true
            }
            assertFalse(vm.uiState.connectionTestMessage.orEmpty().contains("fixture-private-error"))
            control("provider_activate").assertIsNotEnabled()
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)

            control("provider_model_id").performTextReplacement("fixture-01")
            control("provider_activate").assertIsNotEnabled()
            control("provider_test").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { vm.uiState.canActivateProvider }
            assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
            control("provider_activate").assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
            assertEquals("http://127.0.0.1:${socket.localPort}/v1", settings.openAiApiBase)
            assertTrue(settings.hasVerifiedCloudConfig())
            assertEquals(3, exchange.get(8, TimeUnit.SECONDS))

            // The actual Chat switcher now restores the already verified exact stored config.
            compose.onNodeWithTag("silentexec_nav_chat").performClick()
            compose.onNodeWithText("OLLAMA · fixture-01").performClick()
            compose.onNodeWithTag("engine_local_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OFFLINE }
            compose.onNodeWithText("Local GGUF").performClick()
            compose.onNodeWithTag("engine_cloud_provider").performClick()
            compose.waitUntil(timeoutMillis = 12_000) { settings.inferenceSource == InferenceSource.OPENAI_COMPAT }
            assertEquals("OLLAMA", settings.providerPreset)
            assertEquals("fixture-01", settings.openAiApiModel)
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

}
