package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
import com.silentexec.android.nlp.providerErrorMessage
import com.silentexec.android.nlp.verifyChatStream
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.InMemorySharedPreferences
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ProviderActivationAndLoopbackTest {
    @Test fun draftCannotActivateBeforeTestOrAfterAnyEdit() {
        val state = AgentUiState()
        state.apiModel = "fixture-model"
        state.apiKey = "synthetic-fixture-key"
        assertFalse(state.canActivateProvider)
        val first = checkNotNull(state.beginProviderTest())
        assertFalse(state.canActivateProvider)
        assertNull(state.beginProviderTest())
        assertTrue(state.completeProviderTest(first, true))
        assertTrue(state.canActivateProvider)

        val discovery = state.providerDiscoveryRevision
        state.apiModel = "another-model"
        assertEquals(discovery, state.providerDiscoveryRevision)
        assertFalse(state.canActivateProvider)
        val second = checkNotNull(state.beginProviderTest())
        state.apiModel = "fixture-model"
        state.apiModel = "another-model" // Even returning to the same value cannot reuse stale result.
        assertFalse(state.completeProviderTest(second, true))
        assertFalse(state.canActivateProvider)

        val third = checkNotNull(state.beginProviderTest())
        assertTrue(state.completeProviderTest(third, false))
        assertFalse(state.canActivateProvider)
    }

    @Test fun endpointAndProviderEditsDoNotCarryKeyOrVerification() {
        val state = AgentUiState()
        state.apiKey = "synthetic-fixture-key"
        state.apiModel = "fixture"
        assertTrue(state.completeProviderTest(checkNotNull(state.beginProviderTest()), true))
        val revision = state.providerDiscoveryRevision
        state.apiBaseUrl = "https://different.invalid/v1"
        assertEquals("", state.apiKey)
        assertTrue(state.providerDiscoveryRevision > revision)
        assertFalse(state.canActivateProvider)
        state.apiKey = "new-synthetic-key"
        state.selectedPresetId = "GROQ"
        assertEquals("", state.apiKey)
        assertFalse(state.canActivateProvider)
    }

    @Test fun persistedReceiptFollowsExactConfigurationAndCannotActivateLegacyStorage() {
        val prefs = InMemorySharedPreferences()
        val settings = AppSettings(injectedPrefs = prefs)
        assertFalse(settings.activateVerifiedCloudConfig())
        assertEquals(InferenceSource.OFFLINE, settings.inferenceSource)
        assertTrue(settings.saveVerifiedCloudConfig(
            "OLLAMA", "http://127.0.0.1:8080/v1", "fixture-model", ""
        ).isSuccess)
        assertTrue(settings.hasVerifiedCloudConfig())
        assertEquals(InferenceSource.OPENAI_COMPAT, settings.inferenceSource)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.providerPreset = "LOCAL_GGUF"
        val restored = AppSettings(injectedPrefs = prefs)
        assertTrue(restored.activateVerifiedCloudConfig())
        assertEquals("OLLAMA", restored.providerPreset)
        assertEquals("fixture-model", restored.openAiApiModel)
        assertEquals(InferenceSource.OPENAI_COMPAT, restored.inferenceSource)

        restored.inferenceSource = InferenceSource.OFFLINE
        restored.openAiApiModel = "new-model"
        assertFalse(restored.hasVerifiedCloudConfig())
        assertFalse(restored.activateVerifiedCloudConfig())
        assertEquals(InferenceSource.OFFLINE, restored.inferenceSource)

        // A legacy configuration already active remains intact, but cannot be
        // reactivated after switching away without a previously verified receipt.
        restored.inferenceSource = InferenceSource.OPENAI_COMPAT
        assertFalse(restored.activateVerifiedCloudConfig())
        assertEquals(InferenceSource.OPENAI_COMPAT, restored.inferenceSource)
        assertEquals("new-model", restored.openAiApiModel)
    }

    @Test fun oldTestTicketCannotCompleteLaterRetryOfSameDraft() {
        val state = AgentUiState()
        val first = checkNotNull(state.beginProviderTest())
        assertTrue(state.completeProviderTest(first, false))
        val second = checkNotNull(state.beginProviderTest())
        assertFalse(state.completeProviderTest(first, true))
        assertTrue(state.isTestingConnection)
        assertFalse(state.canActivateProvider)
        assertTrue(state.completeProviderTest(second, true))
        assertTrue(state.canActivateProvider)
    }

    @Test fun discoversAllReturnedModelsBut404DoesNotVerifyListedModel() {
        withServer { server, base ->
            val modelIds = (1..35).map { "fixture-%02d".format(it) }
            server.createContext("/v1/models") { exchange ->
                assertEquals("GET", exchange.requestMethod)
                exchange.reply(200, """{"data":[${modelIds.joinToString(",") { """{"id":"$it"}""" }}]}""")
            }
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                posts.incrementAndGet()
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                assertTrue(body.contains("\"model\":\"fixture-35\""))
                assertTrue(body.contains("\"stream\":true"))
                assertNull(exchange.requestHeaders.getFirst("Authorization"))
                exchange.reply(404, """{"error":{"message":"fixture-private-server-text"}}""")
            }
            val client = CloudApiClient(baseUrl = base, model = "fixture-35")
            assertEquals(modelIds, client.fetchModels().getOrThrow())
            val error = client.verifyChatStream().exceptionOrNull() as ProviderFailure
            assertEquals(ProviderFailureKind.MODEL_OR_ENDPOINT, error.kind)
            assertEquals(404, error.httpStatus)
            assertFalse(providerErrorMessage(error, false).contains("fixture-private-server-text"))
            assertFalse(providerErrorMessage(error, true).contains("fixture-private-server-text"))
            assertEquals(1, posts.get())
        }
    }

    @Test fun validatesCompleteSseAndRejectsEmptyTruncatedOrNormalJsonProbe() {
        withServer { server, base ->
            val replies = listOf(
                "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                "data: [DONE]\n\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n",
                """{"choices":[{"message":{"content":"OK"},"finish_reason":"stop"}]}""",
                "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n"
            )
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                exchange.requestBody.close()
                exchange.reply(200, replies[posts.getAndIncrement()], "text/event-stream")
            }
            val client = CloudApiClient(base, "fixture")
            assertTrue(client.verifyChatStream().isSuccess)
            repeat(4) {
                assertEquals(ProviderFailureKind.INVALID_RESPONSE, (client.verifyChatStream().exceptionOrNull() as ProviderFailure).kind)
            }
            assertEquals(5, posts.get())
        }
    }

    @Test fun redirectsAndAuthenticationFailuresDoNotRetryOrExposeBody() {
        withServer { server, base ->
            val calls = AtomicInteger()
            val targetCalls = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                exchange.requestBody.close()
                if (calls.getAndIncrement() == 0) {
                    exchange.responseHeaders.add("Location", "$base/unapproved")
                    exchange.reply(302, "private fixture")
                } else exchange.reply(401, "private fixture")
            }
            server.createContext("/v1/unapproved") { exchange ->
                targetCalls.incrementAndGet()
                exchange.reply(200, "")
            }
            val client = CloudApiClient(base, "fixture")
            assertEquals(ProviderFailureKind.REDIRECT, (client.verifyChatStream().exceptionOrNull() as ProviderFailure).kind)
            assertEquals(ProviderFailureKind.AUTH, (client.verifyChatStream().exceptionOrNull() as ProviderFailure).kind)
            assertEquals(2, calls.get())
            assertEquals(0, targetCalls.get())
        }
    }

    @Test fun validatesFullEndpointNormalizationAndRejectsEmbeddedQuerySecrets() {
        assertEquals("https://example.invalid/v1/models", CloudApiClient.buildModelsUrl("https://example.invalid/v1/chat/completions/"))
        assertEquals("https://example.invalid/v1/chat/completions", CloudApiClient.buildChatCompletionsUrl("https://example.invalid/v1/models"))
        assertTrue(runCatching { CloudApiClient.validateProviderEndpoint("https://example.invalid/v1?key=synthetic", true) }.isFailure)
    }

    private fun withServer(block: (HttpServer, String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        try {
            block(server, "http://127.0.0.1:${server.address.port}/v1")
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.reply(status: Int, body: String, mime: String = "application/json") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        responseHeaders.set("Content-Type", mime)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
        close()
    }
}
