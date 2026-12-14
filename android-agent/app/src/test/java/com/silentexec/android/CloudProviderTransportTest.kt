package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudProviderTransportTest {
    @Test
    fun acceptsHttpsAndOnlyUnauthenticatedLoopbackHttp() {
        assertEquals("https", CloudApiClient.validateProviderEndpoint(
            "https://provider.example/v1/models", hasApiKey = true
        ).protocol)
        listOf("localhost", "127.0.0.1", "[::1]").forEach { host ->
            assertEquals("http", CloudApiClient.validateProviderEndpoint(
                "http://$host:8080/v1/models", hasApiKey = false
            ).protocol)
        }
    }

    @Test
    fun rejectsNonLocalCleartextAndEmbeddedCredentialsBeforeOpeningAConnection() {
        listOf(
            "http://provider.example/v1/models" to false,
            "http://127.0.0.1:8080/v1/models" to true,
            "http://localhost.example/v1/models" to false,
            "https://name@provider.example/v1/models" to false
        ).forEach { (url, hasKey) ->
            assertTrue(runCatching { CloudApiClient.validateProviderEndpoint(url, hasKey) }.isFailure)
        }
    }

    @Test
    fun verifiesThatEveryPublicRequestPathRejectsNonLocalCleartext() {
        val client = CloudApiClient(baseUrl = "http://provider.example/v1")
        assertTrue(client.fetchModels().exceptionOrNull() is IllegalArgumentException)
        assertTrue(client.generateCompletion("fixture policy", "fixture prompt").exceptionOrNull() is IllegalArgumentException)
        assertTrue(client.generateChatStream(listOf("user" to "fixture prompt"), onToken = {}).exceptionOrNull() is IllegalArgumentException)
    }
}
