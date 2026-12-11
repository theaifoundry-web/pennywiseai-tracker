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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
    suspend fun complete(apiKey: String, system: String, user: String, maxTokens: Int = 2048): String {
        val body = buildJsonObject {
            put("model", MODEL)
            put("max_tokens", maxTokens)
            put("system", system)
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", user)
                    }
                )
            }
        }
        val response = client.post(ENDPOINT) {
            header("x-api-key", apiKey)
            header("anthropic-version", API_VERSION)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val reason = runCatching {
                json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            throw ClaudeException(
                when (response.status.value) {
                    401 -> "Claude didn't accept the API key. Check it in Settings."
                    429 -> "Claude is rate-limiting this key. Try again in a minute."
                    else -> reason ?: "Claude returned an error (${response.status.value})."
                }
            )
        }
        val content = json.parseToJsonElement(text).jsonObject["content"] as? JsonArray
            ?: throw ClaudeException("Claude sent an empty reply.")
        return content.mapNotNull { block ->
            val o = block as? JsonObject ?: return@mapNotNull null
            if (o["type"]?.jsonPrimitive?.contentOrNull == "text") o["text"]?.jsonPrimitive?.contentOrNull else null
        }.joinToString("")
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
        /** Fast and inexpensive, which suits short classification calls. */
        const val MODEL = "claude-haiku-5-5"
    }
}
