package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** No socket or provider account: only synthetic HttpURLConnection fixtures. */
class CloudApiCompletionCancellationTest {
    private val endpoint = "https://fixture.invalid/v1/chat/completions"
    private val client = CloudApiClient(baseUrl = "https://fixture.invalid/v1")
    private val successfulJson = """{"choices":[{"message":{"content":"fixture reply"}}]}"""

    private class FakeConnection(
        val status: Int,
        private val response: String = "",
        private val onResponse: () -> Unit = {},
        private val onErrorBody: () -> Unit = {},
        private val onSuccessBody: () -> Unit = {},
        private val onDisconnect: () -> Unit = {}
    ) : HttpURLConnection(URL("https://fixture.invalid/v1/chat/completions")) {
        var outputRequests = 0
            private set
        var disconnects = 0
            private set
        private val bytes = ByteArrayOutputStream()
        val requestBody: String get() = bytes.toString(Charsets.UTF_8.name())
        override fun connect(): Unit = error("The fixture must never open a real socket")
        override fun usingProxy(): Boolean = false
        override fun disconnect() { disconnects++; onDisconnect() }
        override fun getOutputStream(): OutputStream {
            outputRequests++
            return bytes
        }
        override fun getResponseCode(): Int {
            onResponse()
            return status
        }
        override fun getErrorStream(): InputStream {
            onErrorBody()
            return ByteArrayInputStream("fixture compatibility error".toByteArray())
        }
        override fun getInputStream(): InputStream {
            onSuccessBody()
            return ByteArrayInputStream(response.toByteArray())
        }
    }

    private class Transport(private vararg val responses: FakeConnection) {
        val endpoints = mutableListOf<String>()
        fun open(endpoint: String): HttpURLConnection {
            endpoints.add(endpoint)
            return responses[endpoints.size - 1]
        }
    }

    private fun completion(transport: Transport, cancelled: () -> Boolean = { false }): Result<String> =
        client.generateCompletionWithTransport(
            systemPrompt = "synthetic system",
            userPrompt = "synthetic user",
            useToolCalling = true,
            isCancelled = cancelled,
            openConnection = transport::open
        )

    private fun assertCancelled(result: Result<String>) {
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test fun cancellationOrInterruptionBeforeFirstAttemptNeverOpensTransport() {
        val cancelledTransport = Transport()
        assertCancelled(completion(cancelledTransport) { true })
        assertTrue(cancelledTransport.endpoints.isEmpty())
        val interruptedTransport = Transport()
        try {
            Thread.currentThread().interrupt()
            assertCancelled(completion(interruptedTransport))
            assertTrue(interruptedTransport.endpoints.isEmpty())
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun cancellationAfterConnectionSetupBeforeOutputNeverPosts() {
        var cancelled = false
        val first = FakeConnection(200, successfulJson)
        var opened = 0
        val result = client.generateCompletionWithTransport(
            systemPrompt = "synthetic system", userPrompt = "synthetic user",
            useToolCalling = true, isCancelled = { cancelled },
            openConnection = {
                opened++
                cancelled = true
                first
            }
        )
        assertCancelled(result)
        assertEquals(1, opened)
        assertEquals(0, first.outputRequests)
        assertEquals(1, first.disconnects)
    }

    @Test fun expiryDuringCompatibilityErrorOrCleanupNeverStartsSecondPost() {
        for (whenExpired in listOf("status", "cleanup")) {
            var cancelled = false
            val first = FakeConnection(
                400,
                onResponse = { if (whenExpired == "status") cancelled = true },
                onErrorBody = { error("Error bodies must not be read into diagnostics") },
                onDisconnect = { if (whenExpired == "cleanup") cancelled = true }
            )
            val second = FakeConnection(200, successfulJson)
            val transport = Transport(first, second)
            assertCancelled(completion(transport) { cancelled })
            assertEquals(listOf(endpoint), transport.endpoints)
            assertEquals(1, first.outputRequests)
            assertEquals(1, first.disconnects)
            assertEquals(0, second.outputRequests)
            assertEquals(0, second.disconnects)
        }
    }

    @Test fun unexpiredToolCompatibilityFallbackPostsExactlyOnceMore() {
        val first = FakeConnection(422)
        var priorDisconnected = false
        val second = FakeConnection(200, successfulJson)
        val transport = Transport(first, second)
        val result = client.generateCompletionWithTransport(
            systemPrompt = "synthetic system", userPrompt = "synthetic user",
            useToolCalling = true, isCancelled = { false },
            openConnection = {
                if (transport.endpoints.isNotEmpty()) priorDisconnected = first.disconnects == 1
                transport.open(it)
            }
        )
        assertEquals("fixture reply", result.getOrThrow())
        assertTrue(priorDisconnected)
        assertEquals(listOf(endpoint, endpoint), transport.endpoints)
        assertEquals(1, first.outputRequests)
        assertEquals(1, second.outputRequests)
        assertEquals(1, first.disconnects)
        assertEquals(1, second.disconnects)
        assertEquals("POST", first.requestMethod)
        assertEquals("POST", second.requestMethod)
        assertTrue(first.requestBody.contains("\"tools\""))
        assertFalse(first.requestBody.contains("\"response_format\""))
        assertTrue(second.requestBody.contains("\"response_format\""))
        assertFalse(second.requestBody.contains("\"tools\""))
    }

    @Test fun rejectedCompatibilityFallbackDoesNotRetryAgain() {
        val first = FakeConnection(400)
        val second = FakeConnection(400)
        val transport = Transport(first, second)
        val result = completion(transport)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("HTTP 400"))
        assertEquals(listOf(endpoint, endpoint), transport.endpoints)
        assertEquals(1, first.outputRequests)
        assertEquals(1, second.outputRequests)
        assertEquals(1, first.disconnects)
        assertEquals(1, second.disconnects)
    }

    @Test fun successBodyOrCleanupAfterCancellationCannotReturnCompletion() {
        for (whenExpired in listOf("body", "cleanup")) {
            var cancelled = false
            val first = FakeConnection(200, successfulJson,
                onSuccessBody = { if (whenExpired == "body") cancelled = true },
                onDisconnect = { if (whenExpired == "cleanup") cancelled = true })
            val transport = Transport(first)
            assertCancelled(completion(transport) { cancelled })
            assertEquals(listOf(endpoint), transport.endpoints)
            assertEquals(1, first.outputRequests)
            assertEquals(1, first.disconnects)
        }
    }

    @Test fun parallelControlIsSentOnlyToDocumentedExactCloudRoutes() {
        val supported = listOf(
            "https://api.openai.com/v1",
            "https://API.OPENAI.COM:443/v1/chat/completions",
            "https://api.groq.com/openai/v1",
            "https://openrouter.ai/api/v1/models"
        )
        val unsupported = listOf(
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "http://127.0.0.1:11434/v1",
            "https://ollama.com/v1",
            "https://fixture.invalid/v1",
            "https://api.openai.com.fixture.invalid/v1",
            "https://api.openai.com:444/v1",
            "https://api.openai.com/custom/v1",
            "https://openrouter.ai/not-api/v1"
        )
        for (base in supported + unsupported) {
            val first = FakeConnection(200, successfulJson)
            val transport = Transport(first)
            val result = CloudApiClient(baseUrl = base).generateCompletionWithTransport(
                systemPrompt = "synthetic system", userPrompt = "synthetic user",
                useToolCalling = true, isCancelled = { false }, openConnection = transport::open
            )
            assertEquals("fixture reply", result.getOrThrow())
            val request = Json.parseToJsonElement(first.requestBody) as JsonObject
            if (base in supported) {
                assertEquals(JsonPrimitive(false), request["parallel_tool_calls"])
            } else {
                assertFalse(request.containsKey("parallel_tool_calls"))
            }
            assertEquals(JsonPrimitive("auto"), request["tool_choice"])
            assertEquals(1, transport.endpoints.size)
        }
        val first = FakeConnection(422)
        val second = FakeConnection(200, successfulJson)
        val transport = Transport(first, second)
        assertEquals("fixture reply", CloudApiClient().generateCompletionWithTransport(
            systemPrompt = "synthetic system", userPrompt = "synthetic user",
            useToolCalling = true, isCancelled = { false }, openConnection = transport::open
        ).getOrThrow())
        assertEquals(JsonPrimitive(false), (Json.parseToJsonElement(first.requestBody) as JsonObject)["parallel_tool_calls"])
        val fallback = Json.parseToJsonElement(second.requestBody) as JsonObject
        assertFalse(fallback.containsKey("parallel_tool_calls"))
        assertFalse(fallback.containsKey("tools"))
        assertTrue(fallback.containsKey("response_format"))
        assertEquals(2, transport.endpoints.size)
    }

    @Test fun oneExactToolCallOrTextIsAcceptedWithoutChoosingAnotherProposal() {
        val args = """{"action":"ui_click","target":"#1"}"""
        fun toolCall(name: String = "execute_device_action", type: String = "function", arguments: String = args) =
            """{"type":${JsonPrimitive(type)},"function":{"name":${JsonPrimitive(name)},"arguments":${JsonPrimitive(arguments)}}}"""
        val call = toolCall()
        fun response(calls: String, content: String = "null", finish: String = "tool_calls") =
            """{"choices":[{"finish_reason":"$finish","message":{"content":$content,"tool_calls":$calls}}]}"""
        val single = response("[$call]")
        val first = FakeConnection(200, single)
        val transport = Transport(first)
        assertEquals(args, completion(transport).getOrThrow())
        assertEquals(args, CloudApiClient.extractResponseContent(single))
        // Field names can repeat across different JSON objects, not within
        // one object. The full-envelope check must preserve this valid call.
        val scoped = """{"name":"fixture envelope","choices":[{"message":{"name":"fixture message","content":null,"tool_calls":[$call]}}]}"""
        assertEquals(args, completion(Transport(FakeConnection(200, scoped))).getOrThrow())
        assertEquals(1, transport.endpoints.size)
        val text = response("[]", JsonPrimitive(args).toString(), "stop")
        assertEquals(args, completion(Transport(FakeConnection(200, text))).getOrThrow())
        val nested = """{"action":"ui_type","args":{"text":"hello } [","extra":{"text":"different object"}}}"""
        assertEquals(nested, completion(Transport(FakeConnection(200,
            response("[${toolCall(arguments = nested)}]")))).getOrThrow())
        // The separate text-only path still reaches the established plan parser.
        val plan = """{"steps":[{"action":"ui_back"},{"action":"ui_home"}]}"""
        assertEquals(plan, completion(Transport(FakeConnection(200,
            response("[]", JsonPrimitive(plan).toString(), "stop")))).getOrThrow())
        // Optional ordinary prose is legal with one function call, but must
        // never become planner input, a second action, or a completion proof.
        for (narrative in listOf(
            "I will tap the requested control.",
            "سأفتح التطبيق الآن، ثم أتحقق من النتيجة.",
            "fixture-private-narrative: The current screen is ready.\nI will continue."
        )) {
            val wire = response("[$call]", JsonPrimitive(narrative).toString())
            val one = Transport(FakeConnection(200, wire))
            assertEquals(args, completion(one).getOrThrow())
            assertEquals(args, CloudApiClient.extractResponseContent(wire))
            assertEquals(1, one.endpoints.size)
        }
        val malformed = listOf(
            response("[$call,$call]"),
            // Even apparently valid content may not rescue an ambiguous batch.
            response("[$call,$call]", JsonPrimitive(args).toString()),
            response("[$call,$call]", JsonPrimitive("fixture-private-ambiguous").toString()),
            response("[$call]", JsonPrimitive(args).toString()),
            // Conflicting or malformed secondary protocol is not narrative.
            response("[$call]", JsonPrimitive("Next: $plan").toString()),
            response("[$call]", JsonPrimitive("""{"action":"tap","id":2}""").toString()),
            response("[$call]", JsonPrimitive("""Before {"action":"ui_home"} after""").toString()),
            response("[$call]", JsonPrimitive("fixture-private-ambiguous ```json\n$plan\n```").toString()),
            response("[$call]", JsonPrimitive("<think>hidden</think>$plan").toString()),
            response("[$call]", JsonPrimitive("<tool_call><function=ui_home></function></tool_call>").toString()),
            response("[$call]", JsonPrimitive("<|im_end|>$plan").toString()),
            response("[$call]", JsonPrimitive("Action: tap").toString()),
            response("[$call]", JsonPrimitive("tap (#2)").toString()),
            response("[$call]", JsonPrimitive("action=ui_home").toString()),
            response("[$call]", """{"action":"ui_home"}"""),
            response("[$call]", """["fixture-private-ambiguous"]"""),
            """{"choices":[{"message":{"content":"I will continue.","refusal":"fixture-private-ambiguous","tool_calls":[$call]}}]}""",
            response("[$call]", JsonPrimitive("partial { action: ui_home").toString()),
            response("[$call]", JsonPrimitive("\\u007baction:ui_home\\u007d").toString()),
            response("{}", JsonPrimitive(args).toString()),
            response("[]"),
            response("[$call]", finish = "length"),
            response("[${toolCall(name = "not_offered")}]"),
            response("[${toolCall(type = "other_type")}]"),
            response("[${toolCall(arguments = args + args)}]"),
            response("[${toolCall(arguments = """{"action":"ui_click","steps":[]}""")}]"),
            response("[${toolCall(arguments = """{"action":1}""")}]"),
            response("[${toolCall(arguments = """{"action":"batch_actions","actions":[{"action":"ui_back"},{"action":"ui_home"}]}""")}]"),
            response("[${toolCall(arguments = """{"action":"batch_actions","batch":[{"action":"ui_back"},{"action":"ui_home"}]}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_click","actions":null}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_click","batch":false}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_click","steps":null}""")}]"),
            response("[${toolCall(arguments = """{"action":"tap","id":1}""")}]"),
            response("[${toolCall(arguments = """{"action":"unoffered_action"}""")}]"),
            // Actual downstream parser strips markers globally, even inside
            // keys: it must never materialize another action or children.
            response("[${toolCall(arguments = """{"action":"ui_back","act<think>x</think>ion":"batch_actions","act<think>x</think>ions":[{"action":"ui_back"},{"action":"ui_home"}]}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_back","act<|im_end|>ion":"batch_actions","act<|im_end|>ions":[{"action":"ui_back"},{"action":"ui_home"}]}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_back","act```ion":"batch_actions","act```ions":[{"action":"ui_back"},{"action":"ui_home"}]}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_back","thought":"before<think>fixture-private-ambiguous</think>after"}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_click","target":"#1<|endoftext|>"}""")}]"),
            // Strict JSON parsing otherwise collapses duplicate decoded keys.
            response("[${toolCall(arguments = """{"action":"ui_back","action":"ui_home"}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_back","act\u0069on":"ui_home"}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_type","args":{"text":"one","text":"two"}}""")}]"),
            response("[${toolCall(arguments = """{"action":"ui_type","args":{"text":{}}}""")}]"),
            """{"choices":[{"finish_reason":{},"message":{"tool_calls":[$call]}}]}""",
            """{"choices":[{"finish_reason":[],"message":{"content":${JsonPrimitive(args)}}}]}""",
            """{"choices":[{"finish_reason":false,"message":{"tool_calls":[$call]}}]}""",
            """{"choices":[{"message":{"content":${JsonPrimitive(args)},"function_call":{"name":"execute_device_action"}}}]}""",
            """{"choices":[{"message":{"content":${JsonPrimitive(args)}}},{"message":{"content":${JsonPrimitive(args)}}}]}""",
            // A duplicate envelope key must not hide an earlier tool batch,
            // choice/message or terminal state behind a last-wins JSON map.
            """{"choices":[{"message":{"tool_calls":[$call,$call],"tool_calls":null,"content":${JsonPrimitive(plan)}}}]}""",
            """{"choices":[{"message":{"tool_calls":[$call,$call],"tool_\u0063alls":[],"content":${JsonPrimitive(plan)}}}]}""",
            """{"choices":[{"message":{"tool_calls":[$call,$call]}}],"choices":[{"message":{"content":${JsonPrimitive(args)}}}]}""",
            """{"choices":[{"message":{"tool_calls":[$call,$call]},"message":{"content":${JsonPrimitive(args)}}}]}""",
            """{"choices":[{"finish_reason":"length","finish_reason":"stop","message":{"tool_calls":[$call]}}]}""",
            """{"choices":[{"finish_reason":"length","finish_reas\u006fn":"stop","message":{"tool_calls":[$call]}}]}"""
        )
        for (wire in malformed) {
            val conn = FakeConnection(200, wire)
            val one = Transport(conn)
            val result = completion(one)
            assertEquals(ProviderFailureKind.INVALID_RESPONSE, (result.exceptionOrNull() as ProviderFailure).kind)
            assertFalse(result.exceptionOrNull()?.message.orEmpty().contains("fixture-private-ambiguous"))
            assertEquals(1, one.endpoints.size)
            assertEquals(1, conn.outputRequests)
            assertEquals(1, conn.disconnects)
            assertEquals(ProviderFailureKind.INVALID_RESPONSE,
                (runCatching { CloudApiClient.extractResponseContent(wire) }.exceptionOrNull() as ProviderFailure).kind)
        }
        val unsolicited = Transport(FakeConnection(200, single))
        val result = client.generateCompletionWithTransport(
            systemPrompt = "synthetic system", userPrompt = "synthetic user",
            useToolCalling = false, isCancelled = { false }, openConnection = unsolicited::open
        )
        assertEquals(ProviderFailureKind.INVALID_RESPONSE, (result.exceptionOrNull() as ProviderFailure).kind)
        assertEquals(1, unsolicited.endpoints.size)
    }
}
