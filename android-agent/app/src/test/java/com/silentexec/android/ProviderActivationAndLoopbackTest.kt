package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
import com.silentexec.android.nlp.providerErrorMessage
import com.silentexec.android.nlp.providerVerificationOutputLimit
import com.silentexec.android.nlp.verifyChatStream
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.InMemorySharedPreferences
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        withServer(2) { server, base ->
            val modelIds = fixtureModelIds()
            server.createContext("/v1/models") { exchange ->
                assertEquals("GET", exchange.requestMethod)
                exchange.reply(200, """{"data":[${modelIds.joinToString(",") { """{"id":"$it"}""" }}]}""")
            }
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                posts.incrementAndGet()
                val body = exchange.requestBody
                assertTrue(body.contains("\"model\":\"fixture-35\""))
                assertTrue(body.contains("\"stream\":true"))
                assertNull(exchange.requestHeaders["authorization"])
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

    private fun fixtureModelIds(): List<String> =
        (1..35).map { String.format(Locale.ROOT, "fixture-%02d", it) }

    @Test fun fixtureIdentifiersAreAsciiEvenUnderArabicDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("ar", Locale.getDefault().language)
            val ids = fixtureModelIds()
            assertEquals(35, ids.size)
            assertEquals("fixture-01", ids.first())
            assertEquals("fixture-35", ids.last())
            assertTrue(ids.all { Regex("fixture-[0-9]{2}").matches(it) })
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun boundedVerificationAllowsVisibleCompletionButRejectsExhaustedReasoning() {
        withServer(3) { server, base ->
            val posts = AtomicInteger()
            val exhausted = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"fixture-private-reasoning\"},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n"
            val complete = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"fixture-private-reasoning\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertNull(exchange.requestHeaders["authorization"])
                val body = Json.parseToJsonElement(exchange.requestBody).jsonObject
                assertEquals("true", body.getValue("stream").jsonPrimitive.content)
                assertEquals("fixture-thinking", body.getValue("model").jsonPrimitive.content)
                val limit = body.getValue("max_tokens").jsonPrimitive.int
                when (posts.getAndIncrement()) {
                    0 -> {
                        assertEquals(512, limit)
                        exchange.reply(200, exhausted, "text/event-stream")
                    }
                    1 -> {
                        assertEquals(2048, limit)
                        exchange.reply(200, complete, "text/event-stream")
                    }
                    2 -> {
                        assertEquals(2048, limit)
                        exchange.reply(200, exhausted, "text/event-stream")
                    }
                    else -> error("Unexpected verification retry")
                }
            }
            val state = AgentUiState().apply {
                apiBaseUrl = base
                apiModel = "fixture-thinking"
                apiKey = ""
            }
            val client = CloudApiClient(state.apiBaseUrl, state.apiModel, state.apiKey)
            fun assertExhausted(result: Result<*>) {
                val error = result.exceptionOrNull() as ProviderFailure
                assertEquals(ProviderFailureKind.INVALID_RESPONSE, error.kind)
                for (ar in listOf(false, true)) {
                    val safe = providerErrorMessage(error, ar)
                    assertFalse(safe.contains("fixture-private-reasoning"))
                    assertTrue(safe.contains(if (ar) "حد رموز الإخراج" else "output token limit"))
                }
            }
            // Model/provider behavior is synthetic. Exercise the old limit on
            // the real production SSE path, then the corrected verifier once.
            val oldTicket = checkNotNull(state.beginProviderTest())
            val oldBudget = client.generateChatStream(
                messages = listOf("user" to "Reply briefly with OK."),
                systemPrompt = "This is a connection test.",
                temperature = 0.0f,
                maxTokens = 512,
                onToken = {},
                requireStreamingProtocol = true
            )
            assertExhausted(oldBudget)
            assertTrue(state.completeProviderTest(oldTicket, oldBudget.isSuccess))
            assertFalse(state.canActivateProvider)

            val validTicket = checkNotNull(state.beginProviderTest())
            val valid = client.verifyChatStream()
            assertTrue(valid.isSuccess)
            assertTrue(state.completeProviderTest(validTicket, valid.isSuccess))
            assertTrue(state.canActivateProvider)

            // The larger but still bounded verification can also exhaust its
            // budget. It must revoke the previous ticket, never activate.
            val finalTicket = checkNotNull(state.beginProviderTest())
            assertFalse(state.canActivateProvider)
            val stillExhausted = client.verifyChatStream()
            assertExhausted(stillExhausted)
            assertTrue(state.completeProviderTest(finalTicket, stillExhausted.isSuccess))
            assertFalse(state.canActivateProvider)
            assertEquals(3, posts.get())
        }
    }

    @Test fun verificationUsesSelectedChatLimitOnceAndCapsUnlimited() {
        // Synthetic provider behavior only. Every request goes through the
        // real HTTP/SSE verifier; no automatic retries or reasoning switches.
        val selections = listOf(512, 1024, 2048, 4096, 8192, 0, 16384, -1, 8192)
        val expected = listOf(512, 1024, 2048, 4096, 8192, 8192, 8192, 2048, 8192)
        val successes = listOf(false, true, false, true, true, true, true, false, false)
        assertEquals(expected, selections.map(::providerVerificationOutputLimit))
        withServer(selections.size) { server, base ->
            val posts = AtomicInteger()
            val exhausted = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"fixture-private-budget\"},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n"
            val complete = "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            server.createContext("/v1/chat/completions") { exchange ->
                val i = posts.getAndIncrement()
                assertTrue("Unexpected retry", i in selections.indices)
                assertEquals("POST", exchange.requestMethod)
                assertNull(exchange.requestHeaders["authorization"])
                val body = Json.parseToJsonElement(exchange.requestBody).jsonObject
                assertEquals("true", body.getValue("stream").jsonPrimitive.content)
                assertEquals("fixture-budget", body.getValue("model").jsonPrimitive.content)
                assertEquals(expected[i], body.getValue("max_tokens").jsonPrimitive.int)
                val messages = body.getValue("messages").jsonArray
                assertEquals(2, messages.size)
                assertEquals("This is a connection test.", messages[0].jsonObject.getValue("content").jsonPrimitive.content)
                assertEquals("Reply briefly with OK.", messages[1].jsonObject.getValue("content").jsonPrimitive.content)
                assertFalse(body.containsKey("reasoning_effort"))
                assertFalse(body.containsKey("thinking"))
                exchange.reply(200, if (successes[i]) complete else exhausted, "text/event-stream")
            }
            val state = AgentUiState().apply {
                apiBaseUrl = base
                apiModel = "fixture-budget"
                apiKey = ""
            }
            val client = CloudApiClient(state.apiBaseUrl, state.apiModel, state.apiKey)
            for (i in selections.indices) {
                val ticket = checkNotNull(state.beginProviderTest())
                assertFalse(state.canActivateProvider)
                val result = client.verifyChatStream(configuredMaxTokens = selections[i])
                assertEquals(successes[i], result.isSuccess)
                if (!successes[i]) {
                    val failure = result.exceptionOrNull() as ProviderFailure
                    assertEquals(ProviderFailureKind.INVALID_RESPONSE, failure.kind)
                    assertFalse(failure.message.orEmpty().contains("fixture-private-budget"))
                }
                assertTrue(state.completeProviderTest(ticket, result.isSuccess))
                assertEquals(successes[i], state.canActivateProvider)
                assertEquals(i + 1, posts.get())
            }
        }
    }

    @Test fun validatesCompleteSseAndRejectsEmptyTruncatedOrNormalJsonProbe() {
        withServer(5) { server, base ->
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
                assertEquals("POST", exchange.requestMethod)
                assertTrue(exchange.requestBody.isNotBlank())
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

    private fun tokenFrame(text: String): String =
        "data: {\"choices\":[{\"delta\":{\"content\":" +
            kotlinx.serialization.json.JsonPrimitive(text) + "},\"finish_reason\":null}]}"

    @Test fun supportsEverySseLineEndingIncludingExactBoundAndMixedFrames() {
        val first = tokenFrame("O")
        val second = tokenFrame("K")
        val done = "data: [DONE]"
        // An accidental extra blank line from CRLF would dispatch the first,
        // incomplete JSON part early and fail rather than yielding O.
        val multilineFirst = "data: {\"choices\":[\r\n" +
            "data: {\"delta\":{\"content\":\"O\"},\"finish_reason\":null}]}\r\n\r\n"
        // Line delimiters are not part of the 512 Ki-character payload bound.
        val exactLimitComment = ":" + "x".repeat(512 * 1024 - 1)
        val replies = listOf(
            "$first\r\r$second\r\r$done\r\r",
            "$first\r\n\r\n$second\r\n\r\n$done\r\n\r\n",
            ": synthetic heartbeat\r\n$first\r\r\n$second\n\n$done\r\n\r",
            "$multilineFirst$second\r\r$done\r\n\r\n",
            "$exactLimitComment\r\n$first\r\r$second\n\n$done\r\r"
        )
        withServer(replies.size + 1) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                val i = posts.getAndIncrement()
                assertTrue("Unexpected retry", i in 0..replies.size)
                exchange.reply(200, replies[i % replies.size], "text/event-stream")
            }
            val client = CloudApiClient(base, "fixture")
            for (i in replies.indices) {
                val tokens = mutableListOf<String>()
                val result = client.generateChatStream(
                    messages = listOf("user" to "synthetic"),
                    onToken = { tokens.add(it) },
                    requireStreamingProtocol = true
                )
                assertEquals("OK", result.getOrThrow())
                assertEquals(listOf("O", "K"), tokens)
                assertEquals(i + 1, posts.get())
            }
            // Test the actual verification path as well as ordinary streaming.
            assertTrue(client.verifyChatStream().isSuccess)
            assertEquals(replies.size + 1, posts.get())
        }
    }

    @Test fun speculativeCompletionPreservesBlanklessAndLargeMultilineFrames() {
        // A large incomplete object followed by whitespace-only data lines
        // must remain admissible without repeated parse of its growing prefix.
        val multiline = buildString {
            append("data: {\r\n")
            repeat(30_000) { append("data:\n") }
            append("data: \"choices\":[{\"delta\":{\"content\":\"O\"},\"finish_reason\":null}]}\r\n")
            // Deliberately no blank separator before the second complete frame.
            append(tokenFrame("K"))
            append("\rdata: [DONE]\r\r")
        }
        val escaped = "O{\\\"}\\\\"
        val separate = tokenFrame(escaped) + "\n" + tokenFrame("K") + "\ndata: [DONE]\n\n"
        val replies = listOf(multiline to listOf("O", "K"), separate to listOf(escaped, "K"))
        withServer(replies.size) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                val index = posts.getAndIncrement()
                assertTrue("Unexpected retry", index in replies.indices)
                exchange.reply(200, replies[index].first, "text/event-stream")
            }
            val client = CloudApiClient(base, "fixture")
            replies.forEachIndexed { index, (_, expected) ->
                val tokens = mutableListOf<String>()
                val result = client.generateChatStream(
                    messages = listOf("user" to "synthetic"), onToken = { tokens.add(it) },
                    requireStreamingProtocol = true
                )
                assertEquals(expected, tokens)
                assertEquals(expected.joinToString(""), result.getOrThrow())
                assertEquals(index + 1, posts.get())
            }
        }
    }

    @Test fun speculativeCompletionWorkIsBoundedAcrossIncompleteCandidates() {
        // This is valid JSON after joining SSE data lines. Each nested object
        // ends in '}', but none terminates the outer event. The cumulative
        // speculative parse work exceeds 16 Mi chars, while the event itself
        // is far below the 512 Ki-character cap. The same JSON emitted as a
        // single data frame must succeed, proving the bound is on speculative
        // work rather than the payload, schema or response size.
        val nested = "{\"v\":\"" + "x".repeat(72) + "\"}"
        val pieces = buildList {
            add("{\"padding\":[")
            repeat(700) { i ->
                if (i > 0) add(",")
                add(nested)
            }
            add("],\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":null}]}")
        }
        val json = pieces.joinToString("\n")
        assertTrue(json.length < 128 * 1024)
        val expensive = pieces.joinToString("\n") { "data: $it" } + "\n\ndata: [DONE]\n\n"
        val normal = "data: " + pieces.joinToString("") + "\n\ndata: [DONE]\n\n"
        withServer(2) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                when (posts.getAndIncrement()) {
                    0 -> exchange.reply(200, expensive, "text/event-stream")
                    1 -> exchange.reply(200, normal, "text/event-stream")
                    else -> error("Unexpected retry")
                }
            }
            val client = CloudApiClient(base, "fixture")
            val tokens = mutableListOf<String>()
            val rejected = client.generateChatStream(
                messages = listOf("user" to "synthetic"), onToken = { tokens.add(it) }, requireStreamingProtocol = true
            )
            assertEquals(ProviderFailureKind.INVALID_RESPONSE,
                (rejected.exceptionOrNull() as ProviderFailure).kind)
            assertTrue(tokens.isEmpty())
            assertEquals(1, posts.get())
            val accepted = client.generateChatStream(
                messages = listOf("user" to "synthetic"), onToken = { tokens.add(it) }, requireStreamingProtocol = true
            )
            assertEquals("OK", accepted.getOrThrow())
            assertEquals(listOf("OK"), tokens)
            assertEquals(2, posts.get())
        }
    }

    @Test fun crTerminatorDispatchesBeforeSplitLfArrives() {
        val firstToken = CountDownLatch(1)
        val posts = AtomicInteger()
        withServer(1) { server, base ->
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals(1, posts.incrementAndGet())
                exchange.replySplitSse(
                    prefix = tokenFrame("O") + "\r\r",
                    // The final CR in prefix is the start of this CRLF.
                    suffix = "\n" + tokenFrame("K") + "\r\n\r\ndata: [DONE]\r\r"
                ) {
                    // A reader that waits to inspect the character after CR
                    // cannot emit O yet; the server never sends LF until it does.
                    assertTrue("Token dispatch waited for LF after CR",
                        firstToken.await(5, TimeUnit.SECONDS))
                }
            }
            val tokens = mutableListOf<String>()
            val result = CloudApiClient(base, "fixture").generateChatStream(
                messages = listOf("user" to "synthetic"),
                onToken = {
                    tokens.add(it)
                    if (tokens.size == 1) {
                        assertEquals("O", it)
                        firstToken.countDown()
                    }
                },
                requireStreamingProtocol = true
            )
            assertEquals("OK", result.getOrThrow())
            assertEquals(listOf("O", "K"), tokens)
            assertEquals(1, posts.get())
        }
    }

    @Test fun crAndMixedFramesKeepResponseBoundsAndRejectMalformedData() {
        val first = tokenFrame("O") + "\r\r"
        val done = "data: [DONE]\r\r"
        val lineLimit = 512 * 1024
        val overlong = ":" + "x".repeat(lineLimit)
        // Each data line fits the line bound. The joined valid JSON would
        // exceed the separate event-data bound if it were not enforced.
        val splitEvent = "data: {" + " ".repeat(300 * 1024) + "\r\n" +
            "data: " + " ".repeat(300 * 1024) +
            "\"choices\":[{\"delta\":{\"content\":\"K\"},\"finish_reason\":null}]}\r\r"
        val exactLimitComment = ":" + "x".repeat(lineLimit - 1) + "\r"
        val replies = listOf(
            first + "data: {\"choices\":[}\r\r" + done,
            first + overlong + "\r" + done,
            first + splitEvent + done,
            // Eight valid-size comments exceed the 4 Mi-character total
            // bound once normalized line separators and existing data count.
            first + exactLimitComment.repeat(8) + done
        )
        withServer(replies.size) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                val i = posts.getAndIncrement()
                assertTrue("Unexpected retry", i in replies.indices)
                exchange.reply(200, replies[i], "text/event-stream")
            }
            val client = CloudApiClient(base, "fixture")
            for (i in replies.indices) {
                val tokens = mutableListOf<String>()
                val result = client.generateChatStream(
                    messages = listOf("user" to "synthetic"),
                    onToken = { tokens.add(it) },
                    requireStreamingProtocol = true
                )
                assertEquals(ProviderFailureKind.INVALID_RESPONSE,
                    (result.exceptionOrNull() as ProviderFailure).kind)
                // The first valid token can be emitted; a failed response
                // still cannot be accepted as complete or retry automatically.
                assertEquals(listOf("O"), tokens)
                assertEquals(i + 1, posts.get())
            }
        }
    }

    @Test fun cancellationAfterCrEventDoesNotEmitFollowingTokenOrRetry() {
        withServer(1) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals(1, posts.incrementAndGet())
                exchange.reply(200,
                    tokenFrame("O") + "\r\r" + tokenFrame("K") + "\r\n\r\ndata: [DONE]\r\r",
                    "text/event-stream")
            }
            val tokens = mutableListOf<String>()
            var cancelled = false
            val result = CloudApiClient(base, "fixture").generateChatStream(
                messages = listOf("user" to "synthetic"),
                onToken = { tokens.add(it); cancelled = true },
                requireStreamingProtocol = true,
                isCancelled = { cancelled }
            )
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(listOf("O"), tokens)
            assertEquals(1, posts.get())
        }
    }

    @Test fun crAndCrLfKeepNormalJsonFallbackAndStrictVerificationSeparate() {
        val replies = listOf("\r", "\r\n").map { newline ->
            "{$newline\"choices\":[{\"message\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]$newline}"
        }
        withServer(replies.size * 2) { server, base ->
            val posts = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                val i = posts.getAndIncrement()
                assertTrue("Unexpected retry", i in 0 until replies.size * 2)
                exchange.reply(200, replies[i / 2])
            }
            val client = CloudApiClient(base, "fixture")
            for (i in replies.indices) {
                val tokens = mutableListOf<String>()
                assertEquals("OK", client.generateChatStream(
                    messages = listOf("user" to "synthetic"),
                    onToken = { tokens.add(it) }
                ).getOrThrow())
                assertEquals(listOf("OK"), tokens)
                assertEquals(ProviderFailureKind.INVALID_RESPONSE,
                    (client.verifyChatStream().exceptionOrNull() as ProviderFailure).kind)
                assertEquals((i + 1) * 2, posts.get())
            }
        }
    }

    @Test fun redirectsAndAuthenticationFailuresDoNotRetryOrExposeBody() {
        withServer(2) { server, base ->
            val calls = AtomicInteger()
            val targetCalls = AtomicInteger()
            server.createContext("/v1/chat/completions") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertTrue(exchange.requestBody.isNotBlank())
                if (calls.getAndIncrement() == 0) {
                    exchange.reply(302, "private fixture", extraHeaders = mapOf("Location" to "$base/unapproved"))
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

    @Test fun loopbackFixtureAcceptsBothHttpBodyFramingsWithinBound() {
        fun decode(wire: String, headers: Map<String, String>) =
            DataInputStream(wire.byteInputStream(Charsets.US_ASCII)).readFixtureBody(headers).toString(Charsets.US_ASCII)
        assertEquals("body", decode("body", mapOf("content-length" to "4")))
        assertEquals("body", decode("2\r\nbo\r\n2\r\ndy\r\n0\r\n\r\n", mapOf("transfer-encoding" to "chunked")))
        assertTrue(runCatching { decode("", mapOf("content-length" to "65537")) }.isFailure)
        assertTrue(runCatching { decode("0\r\n\r\n", mapOf("transfer-encoding" to "chunked", "content-length" to "0")) }.isFailure)
    }

    private fun withServer(expectedRequests: Int, block: (LoopbackFixture, String) -> Unit) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val fixture = LoopbackFixture()
        val worker = FutureTask(Callable {
            server.soTimeout = 10_000
            repeat(expectedRequests) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    fixture.handle(socket)
                }
            }
        })
        Thread(worker, "provider-host-loopback-fixture").apply { isDaemon = true; start() }
        try {
            block(fixture, "http://127.0.0.1:${server.localPort}/v1")
            worker.get(8, TimeUnit.SECONDS)
        } catch (failure: Throwable) {
            // Surface request assertion/parser errors, not a later generic client error.
            if (worker.isDone && !worker.isCancelled) worker.get()
            throw failure
        } finally {
            server.close()
            worker.cancel(true)
        }
    }

    private inner class LoopbackFixture {
        private val handlers = ConcurrentHashMap<String, (FixtureExchange) -> Unit>()

        fun createContext(path: String, handler: (FixtureExchange) -> Unit) {
            check(handlers.putIfAbsent(path, handler) == null)
        }

        @Suppress("DEPRECATION")
        fun handle(socket: Socket) {
            val input = DataInputStream(socket.getInputStream().buffered())
            val requestLine = checkNotNull(input.readLine()).split(' ')
            check(requestLine.size == 3 && requestLine[2].startsWith("HTTP/1."))
            val headers = linkedMapOf<String, String>()
            repeat(128) {
                val line = checkNotNull(input.readLine())
                if (line.isEmpty()) {
                    val body = input.readFixtureBody(headers).toString(Charsets.UTF_8)
                    val handler = checkNotNull(handlers[requestLine[1]]) { "Unexpected fixture route" }
                    handler(FixtureExchange(socket, requestLine[0], headers, body))
                    return
                }
                val colon = line.indexOf(':')
                check(colon > 0 && line.length <= 8192)
                val name = line.substring(0, colon).lowercase(Locale.ROOT)
                check(headers.put(name, line.substring(colon + 1).trim()) == null)
            }
            error("Too many fixture request headers")
        }
    }

    private class FixtureExchange(
        private val socket: Socket,
        val requestMethod: String,
        val requestHeaders: Map<String, String>,
        val requestBody: String
    ) {
        fun replySplitSse(prefix: String, suffix: String, beforeSuffix: () -> Unit) {
            val first = prefix.toByteArray(Charsets.UTF_8)
            val rest = suffix.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().apply {
                write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Content-Length: ${first.size + rest.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                write(first)
                flush()
                beforeSuffix()
                write(rest)
                flush()
            }
        }

        fun reply(status: Int, body: String, mime: String = "application/json", extraHeaders: Map<String, String> = emptyMap()) {
            val reason = when (status) {
                200 -> "OK"
                302 -> "Found"
                401 -> "Unauthorized"
                404 -> "Not Found"
                else -> error("Unexpected fixture status")
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            val extra = extraHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status $reason\r\nContent-Type: $mime\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n$extra\r\n").toByteArray(Charsets.US_ASCII))
                write(bytes)
                flush()
            }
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
