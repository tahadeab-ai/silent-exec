package com.silentexec.android.nlp

import java.io.OutputStreamWriter
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A single explicitly requested catalog page, never a chat receipt. */
internal data class ProviderModelCatalog(val modelIds: List<String>, val hasMore: Boolean)

/**
 * OpenAI-compatible Client for SilentExec Android.
 * Supports standard function/tool calling (Gemini, Groq, OpenRouter, OpenAI, Ollama)
 * with clean JSON object fallback.
 */
class CloudApiClient(
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini",
    val apiKey: String = "",
    val connectTimeoutMs: Int = 15000,
    val readTimeoutMs: Int = 30000
) {

    fun generateCompletion(
        systemPrompt: String,
        userPrompt: String,
        useToolCalling: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): Result<String> = generateCompletionWithTransport(
        systemPrompt, userPrompt, useToolCalling, isCancelled, ::openProviderConnection
    )

    /** Internal transport seam for deterministic tests; production always uses
     * the validated provider connection with redirect following disabled. */
    internal fun generateCompletionWithTransport(
        systemPrompt: String,
        userPrompt: String,
        useToolCalling: Boolean,
        isCancelled: () -> Boolean,
        openConnection: (String) -> HttpURLConnection
    ): Result<String> = runCatching {
        fun requireActive() {
            if (Thread.currentThread().isInterrupted || isCancelled()) {
                throw CancellationException("Cloud inference request no longer admitted")
            }
        }

        requireActive()
        val endpoint = buildChatCompletionsUrl(baseUrl)
        // A null result indicates only HTTP 400 or 422 tool-calling
        // compatibility fallback, never a successful or cancelled completion.
        fun attempt(withTools: Boolean): String? {
            requireActive()
            val conn = openConnection(endpoint)
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.setRequestProperty("Content-Type", "application/json")
                if (apiKey.isNotBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                }
                val body = buildRequestBody(
                    model = model,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    useToolCalling = withTools,
                    disableParallelTools = supportsParallelToolControl(endpoint)
                )
                conn.doOutput = true

                // Opening the output stream can initiate the POST. Recheck
                // after local setup as well as before opening the connection.
                requireActive()
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    requireActive()
                    writer.write(body.toString())
                    writer.flush()
                }

                requireActive()
                val responseCode = conn.responseCode
                requireActive()
                if (responseCode !in 200..299) {
                    requireActive()
                    // A missing model, invalid key or quota is not a tool-schema mismatch.
                    if (withTools && responseCode in setOf(400, 422)) return null
                    throw providerHttpFailure(responseCode)
                }

                val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readBoundedText(MAX_JSON_CHARS) }
                requireActive()
                val content = parseCompletionText(responseText, allowTools = withTools)
                requireActive()
                return content
            } finally {
                // Retire this attempt before any compatibility POST. Disconnect
                // does not guarantee an already-issued blocking read ends early.
                runCatching { conn.disconnect() }
            }
        }

        val first = attempt(useToolCalling)
        val result = first ?: checkNotNull(attempt(withTools = false))
        requireActive()
        result
    }.safeProviderResult()

    /**
     * Streams chat completion tokens via OpenAI-compatible SSE (`stream: true`).
     * Supports Gemini, Groq, OpenRouter, OpenAI, and Ollama.
     */
    fun generateChatStream(
        messages: List<Pair<String, String>>,
        systemPrompt: String = "You are SilentExec, a helpful bilingual (Arabic & English) AI assistant.",
        temperature: Float = 0.7f,
        maxTokens: Int = 2048,
        imageDataUrls: List<String> = emptyList(),
        onToken: (String) -> Unit,
        requireStreamingProtocol: Boolean = false,
        isCancelled: () -> Boolean = { false }
    ): Result<String> = runCatching {
        fun requireActive() {
            if (Thread.currentThread().isInterrupted || isCancelled()) throw CancellationException("Cloud request cancelled")
        }

        requireActive()
        val endpoint = buildChatCompletionsUrl(baseUrl)
        val conn = openProviderConnection(endpoint)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = 60_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            val body = buildStreamingChatBody(messages, systemPrompt, temperature, maxTokens, imageDataUrls)
            conn.doOutput = true
            requireActive()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                requireActive()
                writer.write(body.toString())
                writer.flush()
            }
            requireActive()
            val code = conn.responseCode
            requireActive()
            if (code !in 200..299) throw providerHttpFailure(code)

            val fullText = StringBuilder()
            var completed = false
            var eventData = StringBuilder()
            var lastEventNonWhitespace: Char? = null
            var eventCandidateChanged = false
            // Missing-blank compatibility must not repeatedly copy and parse
            // an arbitrarily long incomplete event within the byte limits.
            var speculativeCharsRemaining = MAX_SSE_SPECULATIVE_CHARS
            var seenData = false
            var totalChars = 0

            fun appendText(value: String) {
                requireActive()
                if (value.length > MAX_RESPONSE_CHARS - fullText.length) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                fullText.append(value)
                onToken(value)
            }

            fun consumeEvent() {
                if (eventData.isEmpty()) return
                val payload = eventData.toString()
                eventData = StringBuilder()
                lastEventNonWhitespace = null
                eventCandidateChanged = false
                if (payload == "[DONE]") {
                    completed = true
                    return
                }
                val root = parseProviderJson(payload)
                if (root.containsKey("error")) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                val choices = root["choices"] as? JsonArray ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                if (choices.isEmpty()) return // usage-only frame
                val choice = choices[0] as? JsonObject ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                val delta = choice["delta"] as? JsonObject
                val message = choice["message"] as? JsonObject
                val content = (delta?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?: (message?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                if (!content.isNullOrEmpty()) appendText(content)
                val reason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
                if (reason == "length" && requireStreamingProtocol) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                if (reason == "stop" || reason == "length") completed = true
                else if (reason != null && reason != "null") throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            }

            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val lines = BoundedSseReader(reader)
                while (true) {
                    requireActive()
                    val line = lines.readLine(MAX_SSE_LINE_CHARS) ?: break
                    totalChars += line.length + 1
                    if (totalChars > MAX_RESPONSE_CHARS) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                    if (line.isEmpty()) {
                        consumeEvent()
                        if (completed) break
                    } else if (line.startsWith("data:")) {
                        seenData = true
                        val chunk = line.substringAfter("data:").removePrefix(" ")
                        // Accommodate servers omitting the blank SSE separator,
                        // but never rescan an incomplete object on every empty
                        // data line. Only a changed candidate ending in '}' can
                        // be a complete JSON object. Bound aggregate speculative
                        // work for the whole response even for adversarial input
                        // ending each line in a nested closing brace.
                        val candidateDone = eventData.length == 6 && eventData.toString() == "[DONE]"
                        val candidateObject = if (eventCandidateChanged && lastEventNonWhitespace == '}') {
                            eventCandidateChanged = false
                            if (eventData.length > speculativeCharsRemaining) {
                                throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                            }
                            speculativeCharsRemaining -= eventData.length
                            runCatching { json.parseToJsonElement(eventData.toString()) }.getOrNull() is JsonObject
                        } else false
                        if (candidateDone || candidateObject) {
                            consumeEvent()
                            if (completed) break
                        }
                        if (eventData.isNotEmpty()) eventData.append('\n')
                        if (chunk.length > MAX_SSE_LINE_CHARS - eventData.length) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                        eventData.append(chunk)
                        chunk.lastOrNull { !it.isWhitespace() }?.let {
                            lastEventNonWhitespace = it
                            eventCandidateChanged = true
                        }
                    } else if (!seenData && line.trimStart().startsWith("{")) {
                        // Some compatible local servers return one normal JSON document.
                        val remaining = lines.readRemainingText(MAX_JSON_CHARS - line.length)
                        appendText(parseCompletionText(line + "\n" + remaining, allowTools = false))
                        completed = true
                        break
                    }
                }
                if (!completed) consumeEvent()
            }
            requireActive()
            if (!completed || fullText.isBlank() || (requireStreamingProtocol && !seenData)) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            fullText.toString()
        } finally {
            runCatching { conn.disconnect() }
        }
    }.safeProviderResult()

    /**
     * Legacy list callers cannot mistake an explicitly partial page for the
     * whole catalog. The Models UI uses the typed one-page result below.
     */
    fun fetchModels(): Result<List<String>> = fetchModelCatalog().mapCatching { catalog ->
        if (catalog.hasMore) throw ProviderFailure(ProviderFailureKind.INCOMPLETE_DISCOVERY)
        catalog.modelIds
    }

    /** Model discovery is informational. A listed model still needs an actual chat test. */
    internal fun fetchModelCatalog(): Result<ProviderModelCatalog> = runCatching {
        val endpoint = buildModelsUrl(baseUrl)
        val conn = openProviderConnection(endpoint)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = 10_000
            conn.setRequestProperty("Accept", "application/json")
            if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            val code = conn.responseCode
            if (code !in 200..299) throw providerHttpFailure(code)
            readModelCatalog(conn.inputStream)
        } finally {
            runCatching { conn.disconnect() }
        }
    }.safeProviderResult()

    /** Builds exactly the payload sent by the streaming request, without opening a connection. */
    internal fun buildStreamingChatBody(
        messages: List<Pair<String, String>>,
        systemPrompt: String,
        temperature: Float,
        maxTokens: Int,
        imageDataUrls: List<String>
    ): JsonObject {
        val lastUserIdx = messages.indexOfLast { it.first.equals("user", ignoreCase = true) }
        val msgArray = buildJsonArray {
            if (systemPrompt.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
            }
            messages.forEachIndexed { idx, (role, content) ->
                if (idx == lastUserIdx && imageDataUrls.isNotEmpty()) {
                    add(buildJsonObject {
                        put("role", role)
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", content)
                            })
                            for (dataUrl in imageDataUrls) {
                                add(buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject {
                                        put("url", dataUrl)
                                    })
                                })
                            }
                        })
                    })
                } else {
                    add(buildJsonObject {
                        put("role", role)
                        put("content", content)
                    })
                }
            }
        }

        return buildJsonObject {
            put("model", model)
            put("messages", msgArray)
            put("temperature", temperature.coerceIn(0.0f, 1.5f).toDouble())
            if (maxTokens > 0) {
                put("max_tokens", maxTokens)
            }
            put("stream", true)
        }
    }

    private fun openProviderConnection(endpoint: String): HttpURLConnection =
        (validateProviderEndpoint(endpoint, hasApiKey = apiKey.isNotBlank()).openConnection() as HttpURLConnection).apply {
            // Resolve redirects in configuration, never by resending secrets or prompts to another URL.
            instanceFollowRedirects = false
        }

    companion object {
        internal fun validateProviderEndpoint(endpoint: String, hasApiKey: Boolean): URL {
            val parsed = runCatching { URI(endpoint) }.getOrNull()
            require(parsed != null && parsed.host != null && parsed.userInfo == null && parsed.fragment == null && parsed.rawQuery == null) {
                "Enter a valid provider URL without embedded credentials or a fragment"
            }
            val host = parsed.host.lowercase().removeSurrounding("[", "]")
            val loopback = host in setOf("localhost", "127.0.0.1", "::1")
            val secure = parsed.scheme.equals("https", ignoreCase = true)
            val local = parsed.scheme.equals("http", ignoreCase = true) && loopback && !hasApiKey
            require(secure || local) {
                "Provider requests require HTTPS, except unauthenticated local loopback servers"
            }
            return parsed.toURL()
        }

        private val json = Json { ignoreUnknownKeys = true }

        fun buildChatCompletionsUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/').removeSuffix("/models")
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

        internal fun buildModelsUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/').removeSuffix("/chat/completions")
            return if (clean.endsWith("/models")) clean else "$clean/models"
        }

        private const val MAX_JSON_CHARS = 2 * 1024 * 1024
        private const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        private const val MAX_SSE_LINE_CHARS = 512 * 1024
        private const val MAX_SSE_SPECULATIVE_CHARS = 4 * MAX_RESPONSE_CHARS
        private const val MAX_DISCOVERED_MODELS = 20_000

        /** Discovery uses strict UTF-8: replacement characters must not
         * silently change a model ID before the explicit test. */
        internal fun readModelCatalog(stream: InputStream): ProviderModelCatalog {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val body = try {
                InputStreamReader(stream, decoder).buffered().use { it.readBoundedText(MAX_JSON_CHARS) }
            } catch (_: CharacterCodingException) {
                throw ProviderFailure(ProviderFailureKind.INVALID_DISCOVERY)
            } catch (failure: ProviderFailure) {
                if (failure.kind == ProviderFailureKind.INVALID_RESPONSE) {
                    throw ProviderFailure(ProviderFailureKind.INVALID_DISCOVERY)
                }
                throw failure
            }
            return parseModelCatalog(body)
        }

        private fun safeCatalogId(id: String): Boolean {
            if (id.isBlank() || id.length > 512 || id != id.trim()) return false
            var offset = 0
            while (offset < id.length) {
                val point = Character.codePointAt(id, offset)
                if (point in 0xD800..0xDFFF || Character.isISOControl(point) ||
                    Character.getType(point) == Character.FORMAT.toInt()) return false
                offset += Character.charCount(point)
            }
            return true
        }

        /**
         * Validate a bounded single catalog response. A malformed row is not
         * silently discarded. Unknown provider metadata remains compatible.
         * OpenAI has_more and OpenRouter total_count / links.next are informational only:
         * no cursor/URL is retained, followed or sent to another origin.
         */
        internal fun parseModelCatalog(text: String): ProviderModelCatalog {
            fun invalid(): Nothing = throw ProviderFailure(ProviderFailureKind.INVALID_DISCOVERY)
            if (text.length > MAX_JSON_CHARS) invalid()
            val root = try {
                parseProviderJson(text)
            } catch (_: ProviderFailure) {
                invalid()
            }
            if (!hasUniqueJsonKeys(text) || root.containsKey("error")) invalid()
            val data = root["data"] as? JsonArray ?: invalid()
            if (data.size > MAX_DISCOVERED_MODELS) invalid()
            val ids = linkedSetOf<String>()
            for (item in data) {
                val id = ((item as? JsonObject)?.get("id") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.contentOrNull ?: invalid()
                if (!safeCatalogId(id) || !ids.add(id)) invalid()
            }
            val countMore = when (val count = root["total_count"]) {
                null -> false
                is JsonPrimitive -> {
                    if (count.isString || !Regex("0|[1-9][0-9]*").matches(count.content)) invalid()
                    val total = count.content.toLongOrNull() ?: invalid()
                    if (total < data.size.toLong()) invalid()
                    total > data.size.toLong()
                }
                else -> invalid()
            }
            val cursorMore = when (val more = root["has_more"]) {
                null -> false
                is JsonPrimitive -> {
                    if (more.isString) invalid()
                    when (more.content) {
                        "true" -> true
                        "false" -> false
                        else -> invalid()
                    }
                }
                else -> invalid()
            }
            val linkMore = when (val links = root["links"]) {
                null, JsonNull -> false
                is JsonObject -> when (val next = links["next"]) {
                    null, JsonNull -> false
                    is JsonPrimitive -> {
                        val value = next.takeIf { it.isString }?.contentOrNull ?: invalid()
                        if (value.isBlank() || value.length > 4096 || value != value.trim() ||
                            value.any { it.isISOControl() }) invalid()
                        true
                    }
                    else -> invalid()
                }
                else -> invalid()
            }
            return ProviderModelCatalog(ids.sorted(), countMore || cursorMore || linkMore)
        }

        private fun parseProviderJson(text: String): JsonObject =
            runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)

        // One cloud response must not dispatch a batch based on the same
        // device observation. Do not pick the first tool or fall back to
        // message.content if a nonempty tool batch was returned.
        private fun parseCompletionText(responseText: String, allowTools: Boolean): String {
            fun invalid(): Nothing = throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val root = parseProviderJson(responseText)
            // JSON's map representation hides duplicate decoded names; apply
            // the same unique-key boundary to the response envelope before
            // selecting a choice, tool list or plain content.
            if (!hasUniqueJsonKeys(responseText) || root.containsKey("error")) invalid()
            val choices = root["choices"] as? JsonArray ?: invalid()
            val first = choices.singleOrNull() as? JsonObject ?: invalid()
            val message = first["message"] as? JsonObject ?: invalid()
            val reason = when (val value = first["finish_reason"]) {
                null, kotlinx.serialization.json.JsonNull -> null
                is JsonPrimitive -> value.takeIf { it.isString }?.content ?: invalid()
                else -> invalid()
            }
            if (reason != null && reason !in setOf("stop", "length", "tool_calls")) invalid()
            // The legacy function_call envelope was never requested.
            if (message["function_call"]?.let { it != kotlinx.serialization.json.JsonNull } == true) invalid()
            val calls = when (val value = message["tool_calls"]) {
                null, kotlinx.serialization.json.JsonNull -> null
                is JsonArray -> value
                else -> invalid()
            }
            val contentValue = message["content"]
            val content = (contentValue as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (contentValue != null && contentValue != kotlinx.serialization.json.JsonNull && content == null) invalid()
            if (!calls.isNullOrEmpty()) {
                if (!allowTools || calls.size != 1 || reason == "length" || !isOptionalToolNarrative(content) ||
                    message["refusal"]?.let { it != kotlinx.serialization.json.JsonNull } == true) invalid()
                val call = calls.single() as? JsonObject ?: invalid()
                val type = (call["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (type != "function") invalid()
                val function = call["function"] as? JsonObject ?: invalid()
                val name = (function["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (name != "execute_device_action") invalid()
                val args = (function["arguments"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: invalid()
                // Tool arguments must be exactly one object, not a second
                // protocol, concatenated proposals or a queued multi-step plan.
                val parsed = parseProviderJson(args)
                val action = (parsed["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (action == null || action !in DEVICE_ACTION_NAMES ||
                    parsed.keys.any { it in setOf("actions", "batch", "steps") } ||
                    !hasUniqueJsonKeys(args)) invalid()

                // PromptFormatter is intentionally tolerant for plain local
                // model output: it strips thinking/template markers globally
                // and deduplicates keys. A strict cloud function must not
                // become a different JSON object at that downstream boundary.
                val normalizedJson = runCatching { PromptFormatter.extractActionJson(args) }
                    .getOrNull() ?: invalid()
                if (parseProviderJson(normalizedJson) != parsed) invalid()
                val direct = runCatching {
                    PromptFormatter.normalizeCommand(com.silentexec.android.core.ActionJson.fromLlmJson(args))
                }.getOrNull() ?: invalid()
                val downstream = (runCatching { PromptFormatter.parsePlanOrSingleAction(args) }
                    .getOrNull() as? PlanOrAction.Action)?.actionCommand ?: invalid()
                if (downstream != direct || downstream.action.wireName != action ||
                    downstream.actions != null || downstream.batch != null) invalid()
                return args
            }
            if (reason == "tool_calls") invalid()
            return content?.takeIf { it.isNotBlank() } ?: invalid()
        }

        /**
         * Some compatible providers supply prose as well as a function call.
         * Only the validated function arguments may reach the planner. Admit
         * ordinary narrative, but reject code-shaped text rather than trying
         * to interpret it or choose between competing proposals. Delimiters
         * cover the downstream JSON/array/XML/think/template/fence grammars,
         * including malformed and escaped alternatives; assignment and call
         * notation is deliberately not treated as prose.
         */
        private fun isOptionalToolNarrative(content: String?): Boolean {
            if (content.isNullOrBlank()) return true
            if (content.any { it in "{}[]<>`\\()=" ||
                    (it.isISOControl() && it !in "\n\r\t") }) return false
            return !Regex(
                """\b(?:action|actions|batch|steps|tool_calls|function_call|arguments|target|args)\s*:""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(content)
        }

        /**
         * json.parseToJsonElement has already verified the entire JSON
         * syntax. Its object map nevertheless collapses duplicate keys. Scan
         * only string-key positions in that valid input, keeping a separate
         * decoded-name set for each container, so escaped aliases such as
         * action and act\u0069on cannot be silently collapsed.
         */
        private fun hasUniqueJsonKeys(source: String): Boolean = runCatching {
            val containers = ArrayDeque<MutableSet<String>>()
            var pos = 0
            while (pos < source.length) {
                when (source[pos]) {
                    '{', '[' -> { containers.addLast(mutableSetOf()); pos++ }
                    '}', ']' -> { containers.removeLast(); pos++ }
                    '"' -> {
                        val start = pos++
                        while (pos < source.length) {
                            val ch = source[pos++]
                            if (ch == '\\') pos++ else if (ch == '"') break
                        }
                        var next = pos
                        while (next < source.length && source[next].isWhitespace()) next++
                        if (next < source.length && source[next] == ':') {
                            val key = (json.parseToJsonElement(source.substring(start, pos)) as? JsonPrimitive)
                                ?.takeIf { it.isString }?.content ?: error("Invalid JSON key")
                            check(containers.last().add(key)) { "Duplicate JSON key" }
                        }
                    }
                    else -> pos++
                }
            }
            containers.isEmpty()
        }.getOrDefault(false)

        // Documented Chat Completions parameter on these exact public routes.
        // Custom/loopback, Gemini compatibility, and Ollama must not receive
        // an unverified field. The response gate above applies to every route,
        // including models/providers that ignore the optional request control.
        private fun supportsParallelToolControl(endpoint: String): Boolean {
            val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.port !in setOf(-1, 443) ||
                uri.userInfo != null || uri.rawQuery != null || uri.fragment != null) return false
            return when (uri.host?.lowercase(java.util.Locale.ROOT)) {
                "api.openai.com" -> uri.rawPath == "/v1/chat/completions"
                "api.groq.com" -> uri.rawPath == "/openai/v1/chat/completions"
                "openrouter.ai" -> uri.rawPath == "/api/v1/chat/completions"
                else -> false
            }
        }

        private fun BufferedReader.readBoundedText(limit: Int): String {
            if (limit < 0) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val result = StringBuilder()
            val chunk = CharArray(4096)
            while (true) {
                val count = read(chunk)
                if (count < 0) break
                if (count > limit - result.length) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                result.append(chunk, 0, count)
            }
            return result.toString()
        }

        /** Per-response SSE line state, using the HTML event-stream CR/LF/CRLF delimiters. */
        private class BoundedSseReader(private val reader: BufferedReader) {
            private var skipLf = false

            private fun readChar(): Int {
                val code = reader.read()
                if (!skipLf) return code
                skipLf = false
                return if (code == '\n'.code) reader.read() else code
            }

            fun readLine(limit: Int): String? {
                if (limit < 0) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                val result = StringBuilder()
                while (true) {
                    val code = readChar()
                    if (code == -1) return if (result.isEmpty()) null else result.toString()
                    if (code == '\r'.code) {
                        // CR terminates immediately; do not block for a possible LF.
                        skipLf = true
                        return result.toString()
                    }
                    if (code == '\n'.code) return result.toString()
                    if (result.length >= limit) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                    result.append(code.toChar())
                }
            }

            // The normal-JSON fallback must also consume a pending CRLF's LF,
            // but must not normalize any subsequent JSON characters.
            fun readRemainingText(limit: Int): String {
                if (limit < 0) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                if (!skipLf) return reader.readBoundedText(limit)
                val first = readChar()
                if (first == -1) return ""
                if (limit == 0) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                return first.toChar().toString() + reader.readBoundedText(limit - 1)
            }
        }

        private fun <T> Result<T>.safeProviderResult(): Result<T> = fold(
            onSuccess = { Result.success(it) },
            onFailure = { if (it is CancellationException) Result.failure(it) else Result.failure(providerFailure(it)) }
        )

        fun buildRequestBody(
            model: String,
            systemPrompt: String,
            userPrompt: String,
            useToolCalling: Boolean,
            disableParallelTools: Boolean = false
        ): JsonObject {
            val messages = buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                })
            }

            return buildJsonObject {
                put("model", model)
                put("messages", messages)
                put("temperature", 0.0)
                if (useToolCalling) {
                    put("tools", buildDeviceActionTools())
                    put("tool_choice", "auto")
                    if (disableParallelTools) put("parallel_tool_calls", false)
                } else {
                    put("response_format", buildJsonObject {
                        put("type", "json_object")
                    })
                }
            }
        }

        // The request and response must agree on the exact single-action wire
        // vocabulary. In particular, lenient decoder aliases and batch_actions
        // are not tools offered by this transport.
        private val DEVICE_ACTION_NAMES = listOf(
            "ui_click", "ui_type", "ui_scroll", "open_android_app", "open_url",
            "ui_back", "ui_home", "set_volume", "create_note", "copy_to_clipboard",
            "web_fetch", "read_file", "write_file", "memory_save",
            "delete_file", "reply", "done"
        )

        fun buildDeviceActionTools(): JsonArray {
            val parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("thought", buildJsonObject {
                        put("type", "string")
                        put("description", "Short 1-sentence reasoning about the current screen and next step.")
                    })
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { DEVICE_ACTION_NAMES.forEach { add(JsonPrimitive(it)) } })
                    })
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("description", "Element index (#0, #1), visible label, app name, URL, or final reply text.")
                    })
                    put("args", buildJsonObject {
                        put("type", "object")
                        put("description", "Optional arguments such as {\"text\":\"...\"} or {\"direction\":\"down\"}.")
                    })
                    put("platform", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(JsonPrimitive("android"))
                            add(JsonPrimitive("any"))
                        })
                    })
                    put("confidence", buildJsonObject {
                        put("type", "number")
                    })
                })
                put("required", buildJsonArray {
                    add(JsonPrimitive("thought"))
                    add(JsonPrimitive("action"))
                    add(JsonPrimitive("platform"))
                    add(JsonPrimitive("confidence"))
                })
            }

            return buildJsonArray {
                add(buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", "execute_device_action")
                        put("description", "Propose one Android accessibility or system action per response. Never request parallel device actions.")
                        put("parameters", parameters)
                    })
                })
            }
        }

        // Keep the compatibility helper subject to the same single-response
        // safety boundary; callers must not recover by selecting tool_calls[0].
        fun extractResponseContent(responseText: String): String =
            parseCompletionText(responseText, allowTools = true)

        fun extractStreamDelta(payload: String): String? {
            val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return null
            val choices = root["choices"]?.jsonArray ?: return null
            if (choices.isEmpty()) return null
            val first = choices[0].jsonObject
            val delta = first["delta"]?.jsonObject
            val deltaContent = runCatching { delta?.get("content")?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (!deltaContent.isNullOrEmpty()) return deltaContent
            val msgContent = runCatching {
                first["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            return msgContent
        }
    }
}
