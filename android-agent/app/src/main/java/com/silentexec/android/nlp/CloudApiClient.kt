package com.silentexec.android.nlp

import java.io.OutputStreamWriter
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
        // A null result indicates only the existing HTTP 400..422 tool-calling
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
                OutputStreamWriter(conn.outputStream).use { writer ->
                    requireActive()
                    writer.write(body.toString())
                    writer.flush()
                }

                requireActive()
                val responseCode = conn.responseCode
                requireActive()
                if (responseCode !in 200..299) {
                    val errorBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    requireActive()
                    if (withTools && responseCode in 400..422) return null
                    throw IllegalStateException("Cloud API error HTTP $responseCode: $errorBody")
                }

                val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                requireActive()
                val content = extractResponseContent(responseText)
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
    }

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
        isCancelled: () -> Boolean = { false }
    ): Result<String> = runCatching {
        val endpoint = buildChatCompletionsUrl(baseUrl)
        val conn = openProviderConnection(endpoint)
        conn.requestMethod = "POST"
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = 60_000

        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "text/event-stream")

        if (apiKey.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
        }

        val body = buildStreamingChatBody(messages, systemPrompt, temperature, maxTokens, imageDataUrls)

        conn.doOutput = true
        OutputStreamWriter(conn.outputStream).use { writer ->
            writer.write(body.toString())
            writer.flush()
        }

        val responseCode = conn.responseCode
        if (responseCode !in 200..299) {
            val errorBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            throw IllegalStateException("Cloud API error HTTP $responseCode: $errorBody")
        }

        val fullText = StringBuilder()
        val reader = conn.inputStream.bufferedReader()
        reader.useLines { lines ->
            for (rawLine in lines) {
                if (isCancelled()) {
                    conn.disconnect()
                    break
                }
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith(":")) continue
                if (line == "data: [DONE]" || line == "data:[DONE]") break
                if (line.startsWith("data:")) {
                    val payload = line.removePrefix("data:").trim()
                    val delta = extractStreamDelta(payload)
                    if (!delta.isNullOrEmpty()) {
                        fullText.append(delta)
                        onToken(delta)
                    }
                } else if (line.startsWith("{")) {
                    // Non-SSE fallback JSON response
                    val fallback = extractResponseContent(line)
                    if (fallback.isNotEmpty()) {
                        fullText.append(fallback)
                        onToken(fallback)
                    }
                    break
                }
            }
        }
        fullText.toString()
    }

    /**
     * Discovers available model IDs from an OpenAI-compatible `/v1/models` endpoint
     * (works with OpenAI, Groq, OpenRouter, Gemini OpenAI-compat, Ollama, and LM Studio).
     */
    fun fetchModels(): Result<List<String>> = runCatching {
        val trimmed = baseUrl.trim().trimEnd('/')
        val endpoint = if (trimmed.endsWith("/models")) trimmed else "$trimmed/models"
        val conn = openProviderConnection(endpoint).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
            if (apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            }
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            throw IllegalStateException("HTTP $code from /models: $err")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"]?.jsonArray ?: return@runCatching emptyList()
        data.mapNotNull { item ->
            runCatching { item.jsonObject["id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        }.distinct()
    }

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
            require(parsed != null && parsed.host != null && parsed.userInfo == null && parsed.fragment == null) {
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
            val clean = baseUrl.trim().trimEnd('/')
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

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
