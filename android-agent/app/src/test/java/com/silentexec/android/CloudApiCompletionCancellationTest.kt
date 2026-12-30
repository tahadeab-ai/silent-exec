package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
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
}
