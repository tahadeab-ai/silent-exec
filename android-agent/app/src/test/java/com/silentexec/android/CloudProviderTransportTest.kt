package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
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
        assertEquals(ProviderFailureKind.INVALID_CONFIG, (client.fetchModels().exceptionOrNull() as ProviderFailure).kind)
        assertEquals(ProviderFailureKind.INVALID_CONFIG, (client.generateCompletion("fixture policy", "fixture prompt").exceptionOrNull() as ProviderFailure).kind)
        assertEquals(ProviderFailureKind.INVALID_CONFIG, (client.generateChatStream(listOf("user" to "fixture prompt"), onToken = {}).exceptionOrNull() as ProviderFailure).kind)
    }
}
