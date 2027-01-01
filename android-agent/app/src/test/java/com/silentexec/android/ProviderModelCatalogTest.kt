package com.silentexec.android

import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
import com.silentexec.android.nlp.providerErrorMessage
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class ProviderModelCatalogTest {
    @Test fun completeAndUnknownPaginationPreserveExactModelIdsAndMetadataCompatibility() {
        val catalog = CloudApiClient.parseModelCatalog(
            """{"object":"list","data":[{"id":"vendor/model:free","extra":{"supported":["text"]}},{"id":"models/fixture"}],"has_more":false,"first_id":"vendor/model:free","last_id":"models/fixture","links":{"next":null}}"""
        )
        assertEquals(listOf("models/fixture", "vendor/model:free"), catalog.modelIds)
        assertFalse(catalog.hasMore)
        assertFalse(CloudApiClient.parseModelCatalog("""{"data":[{"id":"fixture:latest"}]}""").hasMore)
        assertEquals(emptyList<String>(), CloudApiClient.parseModelCatalog("""{"data":[]}""").modelIds)
    }

    @Test fun explicitIncompleteCatalogSignalsOnlyWithoutRetainingCursorsOrLinks() {
        val cursor = CloudApiClient.parseModelCatalog(
            """{"data":[{"id":"fixture"}],"has_more":true,"last_id":"synthetic-cursor"}"""
        )
        assertTrue(cursor.hasMore)
        assertEquals(listOf("fixture"), cursor.modelIds)
        val link = CloudApiClient.parseModelCatalog(
            """{"data":[{"id":"fixture"}],"links":{"next":"https://example.invalid/synthetic-next"}}"""
        )
        assertEquals(cursor, link)
        assertFalse(link.toString().contains("synthetic-next"))
        assertTrue(CloudApiClient.parseModelCatalog("""{"data":[],"has_more":true}""").hasMore)
    }

    @Test fun totalCountIsExactNonnegativeIntegerAndCannotUnderstateReturnedRows() {
        assertFalse(CloudApiClient.parseModelCatalog("""{"data":[{"id":"fixture"}],"total_count":1}""").hasMore)
        assertTrue(CloudApiClient.parseModelCatalog("""{"data":[{"id":"fixture"}],"total_count":2}""").hasMore)
        assertTrue(CloudApiClient.parseModelCatalog("""{"data":[],"total_count":1}""").hasMore)
        assertFalse(CloudApiClient.parseModelCatalog("""{"data":[],"total_count":0}""").hasMore)
        val invalid = listOf(
            """{"data":[{"id":"fixture"}],"total_count":0}""",
            """{"data":[],"total_count":-1}""",
            """{"data":[],"total_count":"1"}""",
            """{"data":[],"total_count":1.0}""",
            """{"data":[],"total_count":1e0}""",
            """{"data":[],"total_count":9223372036854775808}""",
            """{"data":[],"total_count":null}""",
            """{"data":[],"total_count":1,"total_count":2}"""
        )
        for (body in invalid) assertMalformed(body)
    }

    @Test fun rejectsFormatBidiAndUnpairedSurrogatesButPreservesValidUnicodeIds() {
        val valid = "vendor/نموذج-😀"
        assertEquals(listOf(valid), CloudApiClient.parseModelCatalog("""{"data":[{"id":"$valid"}]}""").modelIds)
        for (id in listOf("model\u202e", "model\u2066", "model\u200d", "model\ud800", "model\udc00")) {
            assertMalformed("""{"data":[{"id":"$id"}]}""")
        }
        for (escaped in listOf("model\\u202e", "model\\u200d", "model\\ud800", "model\\udc00")) {
            assertMalformed("""{"data":[{"id":"$escaped"}]}""")
        }
    }

    @Test fun discoveryByteReaderRejectsMalformedUtf8WithoutReplacingModelIdentifiers() {
        val good = """{"data":[{"id":"fixture/نموذج"}]}""".toByteArray(Charsets.UTF_8)
        assertEquals(listOf("fixture/نموذج"), CloudApiClient.readModelCatalog(ByteArrayInputStream(good)).modelIds)
        val prefix = """{"data":[{"id":"fixture""".toByteArray(Charsets.US_ASCII)
        val suffix = """"}]}""".toByteArray(Charsets.US_ASCII)
        val invalid = listOf(byteArrayOf(0xC3.toByte(), 0x28), byteArrayOf(0xFF.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))
        for (bytes in invalid) {
            val failure = runCatching {
                CloudApiClient.readModelCatalog(ByteArrayInputStream(prefix + bytes + suffix))
            }.exceptionOrNull()
            assertTrue(failure is ProviderFailure)
            assertEquals(ProviderFailureKind.INVALID_DISCOVERY, (failure as ProviderFailure).kind)
        }
    }

    @Test fun malformedRowsAndDuplicateIdentifiersRejectWholeCatalog() {
        val invalid = listOf(
            """{"data":[{"id":"valid"},null]}""",
            """{"data":[{"id":"valid"},{}]}""",
            """{"data":[{"id":"valid"},{"id":17}]}""",
            """{"data":[{"id":"valid"},{"id":""}]}""",
            """{"data":[{"id":"valid"},{"id":" leading"}]}""",
            """{"data":[{"id":"valid"},{"id":"control\n"}]}""",
            """{"data":[{"id":"valid"},{"id":"valid"}]}""",
            """{"data":[{"id":"${"x".repeat(513)}"}]}"""
        )
        for (body in invalid) assertMalformed(body)
    }

    @Test fun duplicateJsonFieldsErrorEnvelopesAndNonBooleanPaginationRejectWholeCatalog() {
        val invalid = listOf(
            """{"data":[],"data":[{"id":"fixture"}]}""",
            """{"data":[{"id":"original","i\u0064":"replacement"}]}""",
            """{"data":[{"id":"fixture","extra":{"x":1,"x":2}}]}""",
            """{"data":[{"id":"fixture"}],"error":{"message":"fixture-private-server-text"}}""",
            """{"data":[],"has_more":"true"}""",
            """{"data":[],"has_more":null}""",
            """{"data":[],"has_more":1}""",
            """{"data":[],"links":{"next":false}}""",
            """{"data":[],"links":{"next":""}}""",
            """{"data":[],"links":[]}""",
            """{"data":{}}""",
            """{"data":[}"""
        )
        for (body in invalid) assertMalformed(body)
    }

    @Test fun oversizedCatalogTextAndRowCountRejectWithoutPartialResults() {
        assertMalformed(" ".repeat(2 * 1024 * 1024 + 1))
        val rows = (0..20_000).joinToString(",") { """{"id":"fixture-$it"}""" }
        assertMalformed("""{"data":[$rows]}""")
    }

    @Test fun discoveryErrorsGiveBoundedBilingualManualTestGuidanceWithoutRawPayload() {
        val failure = runCatching {
            CloudApiClient.parseModelCatalog("""{"error":{"message":"fixture-private-server-text"},"data":[]}""")
        }.exceptionOrNull()
        assertTrue(failure is ProviderFailure)
        val error = failure as ProviderFailure
        assertEquals(ProviderFailureKind.INVALID_DISCOVERY, error.kind)
        for (ar in listOf(false, true)) {
            assertFalse(providerErrorMessage(error, ar).contains("fixture-private-server-text"))
            val partial = providerErrorMessage(ProviderFailure(ProviderFailureKind.INCOMPLETE_DISCOVERY), ar)
            assertTrue(partial.contains(if (ar) "اختبر المحادثة" else "test chat"))
        }
    }

    private fun assertMalformed(body: String) {
        val failure = runCatching { CloudApiClient.parseModelCatalog(body) }.exceptionOrNull()
        assertTrue(failure is ProviderFailure)
        assertEquals(ProviderFailureKind.INVALID_DISCOVERY, (failure as ProviderFailure).kind)
    }
}
