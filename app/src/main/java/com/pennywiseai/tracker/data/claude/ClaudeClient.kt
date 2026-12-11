package com.pennywiseai.tracker.data.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Talks to the Claude Messages API with the user's own key. The app has no server of its own
 * in this path: the request goes from the phone straight to api.anthropic.com over HTTPS.
 */
@Singleton
class ClaudeClient @Inject constructor() {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val client by lazy {
        HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 60_000
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 60_000
            }
            expectSuccess = false
        }
    }

    class ClaudeException(message: String) : Exception(message)

    /** Sends one user message and returns Claude's text reply. */
    suspend fun complete(apiKey: String, system: String, user: String, maxTokens: Int = 2048, model: String = MODEL): String {
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", user)
                }
            )
        }
        return send(apiKey, system, messages, tools = null, maxTokens = maxTokens, model = model).mapNotNull { block ->
            val o = block as? JsonObject ?: return@mapNotNull null
            if (o["type"]?.jsonPrimitive?.contentOrNull == "text") o["text"]?.jsonPrimitive?.contentOrNull else null
        }.joinToString("")
    }

    /**
     * One Messages API call. [messages] alternate user and assistant turns, starting with the
     * user. Returns the reply's content blocks (text and tool_use).
     */
    suspend fun send(apiKey: String, system: String, messages: JsonArray, tools: JsonArray?, maxTokens: Int, model: String = MODEL): JsonArray {
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", maxTokens)
            put("system", system)
            put("messages", messages)
            if (tools != null) put("tools", tools)
        }
        val response = try {
            client.post(ENDPOINT) {
                header("x-api-key", apiKey)
                header("anthropic-version", API_VERSION)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ClaudeException("Couldn't reach Claude. Check your internet connection.")
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val reason = runCatching {
                json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            throw ClaudeException(
                when (response.status.value) {
                    401 -> "Claude didn't accept the API key. Check it in Settings → AI."
                    402, 403 -> reason ?: "Claude refused this key. Check its billing and permissions."
                    429 -> "Claude is rate-limiting this key. Try again in a minute."
                    529 -> "Claude is overloaded right now. Try again shortly."
                    else -> reason ?: "Claude returned an error (${response.status.value})."
                }
            )
        }
        return json.parseToJsonElement(text).jsonObject["content"] as? JsonArray
            ?: throw ClaudeException("Claude sent an empty reply.")
    }

    /** Pulls the first JSON object out of a reply, tolerating a code fence or a sentence around it. */
    fun extractJsonObject(reply: String): JsonObject? {
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { json.parseToJsonElement(reply.substring(start, end + 1)).jsonObject }.getOrNull()
    }

    companion object {
        const val ENDPOINT = "https://api.anthropic.com/v1/messages"
        const val API_VERSION = "2023-06-01"
        /** Fast and inexpensive: Ask, where a quick answer matters most. */
        const val MODEL = "claude-haiku-5-5"

        /** Stronger judgement for filing merchants; a run is a few calls, so cost stays small. */
        const val SMART_MODEL = "claude-sonnet-5-5"
    }
}
