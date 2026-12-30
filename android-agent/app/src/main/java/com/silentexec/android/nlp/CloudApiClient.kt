package com.silentexec.android.nlp

import java.io.OutputStreamWriter
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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
                    useToolCalling = withTools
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
                while (true) {
                    requireActive()
                    val line = reader.readBoundedLine(MAX_SSE_LINE_CHARS) ?: break
                    totalChars += line.length + 1
                    if (totalChars > MAX_RESPONSE_CHARS) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                    if (line.isEmpty()) {
                        consumeEvent()
                        if (completed) break
                    } else if (line.startsWith("data:")) {
                        seenData = true
                        val chunk = line.substringAfter("data:").removePrefix(" ")
                        // Accommodate compatible servers omitting a blank SSE separator.
                        // Complete valid data frames can be consumed before a subsequent frame.
                        if (eventData.isNotEmpty() && (eventData.toString() == "[DONE]" ||
                                runCatching { json.parseToJsonElement(eventData.toString()) }.getOrNull() is JsonObject)) {
                            consumeEvent()
                            if (completed) break
                        }
                        if (eventData.isNotEmpty()) eventData.append('\n')
                        if (chunk.length > MAX_SSE_LINE_CHARS - eventData.length) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                        eventData.append(chunk)
                    } else if (!seenData && line.trimStart().startsWith("{")) {
                        // Some compatible local servers return one normal JSON document.
                        val remaining = reader.readBoundedText(MAX_JSON_CHARS - line.length)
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

    /** Model discovery is informational. A listed model still needs an actual chat test. */
    fun fetchModels(): Result<List<String>> = runCatching {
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
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readBoundedText(MAX_JSON_CHARS) }
            val root = parseProviderJson(body)
            val data = root["data"] as? JsonArray ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            if (data.size > MAX_DISCOVERED_MODELS) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            data.mapNotNull { item ->
                ((item as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.takeIf { it.isNotBlank() && it.length <= 512 && it.none { char -> char.isISOControl() } }
            }.distinct().sorted()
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
        private const val MAX_DISCOVERED_MODELS = 20_000

        private fun parseProviderJson(text: String): JsonObject =
            runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)

        private fun parseCompletionText(responseText: String, allowTools: Boolean): String {
            val root = parseProviderJson(responseText)
            if (root.containsKey("error")) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val choices = root["choices"] as? JsonArray ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val first = choices.firstOrNull() as? JsonObject ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val message = first["message"] as? JsonObject ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            val reason = (first["finish_reason"] as? JsonPrimitive)?.contentOrNull
            if (reason != null && reason !in setOf("stop", "length", "tool_calls")) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
            if (allowTools) {
                val calls = message["tool_calls"] as? JsonArray
                val function = (calls?.singleOrNull() as? JsonObject)?.get("function") as? JsonObject
                val args = (function?.get("arguments") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                if (!args.isNullOrBlank()) return args
            }
            val content = (message["content"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            return content?.takeIf { it.isNotBlank() } ?: throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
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

        private fun BufferedReader.readBoundedLine(limit: Int): String? {
            val result = StringBuilder()
            while (true) {
                val code = read()
                if (code == -1) return if (result.isEmpty()) null else result.toString()
                if (code == '\n'.code) return result.toString().removeSuffix("\r")
                if (result.length >= limit) throw ProviderFailure(ProviderFailureKind.INVALID_RESPONSE)
                result.append(code.toChar())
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
            useToolCalling: Boolean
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
                } else {
                    put("response_format", buildJsonObject {
                        put("type", "json_object")
                    })
                }
            }
        }

        fun buildDeviceActionTools(): JsonArray {
            val actionEnum = listOf(
                "ui_click", "ui_type", "ui_scroll", "open_android_app", "open_url",
                "ui_back", "ui_home", "set_volume", "create_note", "copy_to_clipboard",
                "web_fetch", "read_file", "write_file", "memory_save",
                "delete_file", "reply", "done"
            )
            val parameters = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("thought", buildJsonObject {
                        put("type", "string")
                        put("description", "Short 1-sentence reasoning about the current screen and next step.")
                    })
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { actionEnum.forEach { add(JsonPrimitive(it)) } })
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
                        put("description", "Execute a single Android accessibility or system action on the device.")
                        put("parameters", parameters)
                    })
                })
            }
        }

        fun extractResponseContent(responseText: String): String {
            val root = runCatching { json.parseToJsonElement(responseText).jsonObject }.getOrNull()
                ?: return responseText
            val choices = root["choices"]?.jsonArray ?: return responseText
            if (choices.isEmpty()) return responseText

            val first = choices[0].jsonObject
            val message = first["message"]?.jsonObject ?: return responseText

            val toolCalls = runCatching { message["tool_calls"]?.jsonArray }.getOrNull()
            if (toolCalls != null && toolCalls.isNotEmpty()) {
                val fn = toolCalls[0].jsonObject["function"]?.jsonObject
                val argsStr = fn?.get("arguments")?.jsonPrimitive?.contentOrNull
                if (!argsStr.isNullOrBlank()) {
                    return argsStr
                }
            }

            val content = runCatching { message["content"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (!content.isNullOrBlank()) {
                return content
            }
            return responseText
        }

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
