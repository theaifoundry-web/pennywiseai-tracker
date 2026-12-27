package com.pennywiseai.tracker.data.claude

import com.pennywiseai.tracker.data.service.PennyWiseTools
import com.pennywiseai.tracker.domain.service.LlmEvent
import com.pennywiseai.tracker.domain.service.LlmService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ask, answered by Claude with the user's own key instead of the on-device model.
 *
 * Claude only decides what the user means: it picks one of the app's tools (look up spending,
 * compare, plans, add, change or delete a transaction) and the app answers from its own database
 * and asks before writing anything, exactly as with the on-device model. Claude gets the chat
 * (the user's messages and the app's replies), the category names and the account names the
 * system prompt lists; it never gets SMS text or the transaction list.
 */
@Singleton
class ClaudeLlmService @Inject constructor(
    private val settings: ClaudeSettingsStore,
    private val claude: ClaudeClient,
) : LlmService {
    private val lock = Mutex()
    private var system: String? = null
    private var tools: JsonArray? = null
    private val turns = mutableListOf<Pair<String, Boolean>>() // text to isUser

    override suspend fun initialize(modelPath: String): Result<Unit> = Result.success(Unit)

    override suspend fun createConversation(
        systemPrompt: String,
        history: List<Pair<String, Boolean>>,
        withTools: Boolean,
    ): Result<Unit> = lock.withLock {
        system = systemPrompt + "\n\n" + EXTRA_RULES
        tools = if (withTools) TOOLS else null
        turns.clear()
        turns.addAll(history.filter { it.first.isNotBlank() })
        Result.success(Unit)
    }

    override fun sendMessageEvents(message: String): Flow<LlmEvent> = flow {
        val apiKey = settings.apiKey()
        if (!settings.enabled.value || apiKey == null) {
            throw ClaudeClient.ClaudeException("Turn on Claude in Settings → AI to use Ask.")
        }
        val (systemPrompt, toolSet, messages) = lock.withLock {
            turns.add(message to true)
            Triple(system ?: EXTRA_RULES, tools, toMessages(turns.takeLast(MAX_TURNS)))
        }
        val content = claude.send(apiKey, systemPrompt, messages, toolSet, maxTokens = 1024)
        val said = StringBuilder()
        for (block in content) {
            val o = block as? JsonObject ?: continue
            when (o["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> o["text"]?.jsonPrimitive?.contentOrNull?.let {
                    said.append(it)
                    emit(LlmEvent.Text(it))
                }
                "tool_use" -> {
                    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: continue
                    val input = (o["input"] as? JsonObject)?.let { toKotlin(it) as? Map<*, *> }.orEmpty()
                    @Suppress("UNCHECKED_CAST")
                    emit(LlmEvent.ToolCall(name, input as Map<String, Any?>))
                    said.append(if (said.isEmpty()) "" else "\n").append("(looked this up with $name)")
                }
            }
        }
        lock.withLock { turns.add(said.toString().ifBlank { "(no reply)" } to false) }
    }.flowOn(Dispatchers.IO)

    override fun hasActiveConversation(): Boolean = system != null

    override suspend fun closeConversation() = lock.withLock {
        system = null
        tools = null
        turns.clear()
    }

    override suspend fun reset() = closeConversation()

    override fun isInitialized(): Boolean = true

    /** Roughly four characters a token: the chat only uses it to decide when to trim history. */
    override suspend fun tokenCount(): Int? = lock.withLock {
        if (system == null) null else ((system?.length ?: 0) + turns.sumOf { it.first.length }) / 4
    }

    private companion object {
        const val MAX_TURNS = 30

        val EXTRA_RULES = """
            You are answering inside PennyWise, a budgeting app, for a user in the UAE (AED by default).
            Whenever the user asks about amounts, totals, budgets or bills, call a tool: the app works
            out every figure itself, so never state numbers of your own. To record spending, call
            add_transactions; the app shows a card the user confirms. Keep any text reply short.
        """.trimIndent()

        /** Claude needs alternating turns starting with the user: merge neighbours, drop a leading reply. */
        fun toMessages(turns: List<Pair<String, Boolean>>): JsonArray {
            val merged = mutableListOf<Pair<StringBuilder, Boolean>>()
            for ((text, isUser) in turns) {
                if (merged.isEmpty() && !isUser) continue
                val last = merged.lastOrNull()
                if (last != null && last.second == isUser) last.first.append("\n\n").append(text)
                else merged.add(StringBuilder(text) to isUser)
            }
            return buildJsonArray {
                merged.forEach { (text, isUser) ->
                    add(
                        buildJsonObject {
                            put("role", if (isUser) "user" else "assistant")
                            put("content", text.toString())
                        }
                    )
                }
            }
        }

        fun toKotlin(e: JsonElement): Any? = when (e) {
            is JsonNull -> null
            is JsonPrimitive -> when {
                e.isString -> e.content
                e.booleanOrNull != null -> e.booleanOrNull
                e.longOrNull != null -> e.longOrNull
                else -> e.doubleOrNull
            }
            is JsonObject -> e.mapValues { toKotlin(it.value) }
            is JsonArray -> e.map { toKotlin(it) }
        }

        private fun prop(type: String, description: String) = buildJsonObject {
            put("type", type)
            put("description", description)
        }

        private fun tool(name: String, description: String, props: Map<String, JsonObject>) = buildJsonObject {
            put("name", name)
            put("description", description)
            put(
                "input_schema",
                buildJsonObject {
                    put("type", "object")
                    put("properties", JsonObject(props))
                    put("required", JsonArray(props.keys.map { JsonPrimitive(it) }))
                }
            )
        }

        private val FIND = mapOf(
            "merchant" to prop("string", "Merchant, shop or description words the user used to identify it"),
            "amount" to prop("number", "Amount if the user mentioned one, else 0"),
            "days_ago" to prop("integer", "How many days ago: 0 for today, 1 for yesterday, -1 if not mentioned"),
        )

        val TOOLS: JsonArray = JsonArray(
            listOf(
                tool(
                    PennyWiseTools.ADD_TRANSACTIONS,
                    "Record the transactions the user is telling you about: money they spent, paid, bought, or received.",
                    mapOf(
                        "items" to buildJsonObject {
                            put("type", "array")
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        JsonObject(
                                            mapOf(
                                                "amount" to prop("number", "Amount of money as a number, without currency symbol"),
                                                "merchant" to prop("string", "The shop, service or person the money went to or came from. Never a bank or card."),
                                                "category" to prop("string", "One of the known category names"),
                                                "type" to prop("string", "EXPENSE for money spent or paid (the usual case), INCOME only for money received such as salary, refund or cashback"),
                                                "account" to prop("string", "The bank, card or cash the user mentioned, or empty if not mentioned"),
                                                "currency" to prop("string", "ISO currency code if the user named a currency, e.g. USD, or empty if not mentioned"),
                                                "days_ago" to prop("integer", "How many days ago: 0 for today or if not mentioned, 1 for yesterday"),
                                            )
                                        )
                                    )
                                    put(
                                        "required",
                                        JsonArray(listOf("amount", "merchant", "category", "type", "account", "currency", "days_ago").map { JsonPrimitive(it) })
                                    )
                                }
                            )
                        }
                    )
                ),
                tool(PennyWiseTools.DELETE_TRANSACTION, "Delete a transaction the user recorded earlier, e.g. 'delete the starbucks coffee from yesterday'.", FIND),
                tool(
                    PennyWiseTools.UPDATE_TRANSACTION,
                    "Change the category or merchant name of a transaction the user recorded earlier, e.g. 'the uber yesterday was actually Transportation'.",
                    FIND + mapOf(
                        "new_category" to prop("string", "The new category, or empty to keep it"),
                        "new_merchant" to prop("string", "The new merchant name, or empty to keep it"),
                    )
                ),
                tool(
                    PennyWiseTools.QUERY_SPENDING,
                    "Look up how much the user spent or received: a total, or the biggest categories, merchants or accounts. The app works out the figures.",
                    mapOf(
                        "period" to prop("string", "this_month, last_month, this_week, last_week, today, yesterday, a month as YYYY-MM or a year as YYYY; empty for this month"),
                        "from" to prop("string", "First day as YYYY-MM-DD only when the user gave dates, else empty"),
                        "to" to prop("string", "Last day as YYYY-MM-DD, or empty for today"),
                        "category" to prop("string", "One of the known category names, or empty for all spending"),
                        "merchant" to prop("string", "Merchant or shop name the user asked about, or empty"),
                        "group_by" to prop("string", "none for a total, or category, merchant or account for the biggest ones"),
                    )
                ),
                tool(
                    PennyWiseTools.PLANNING_STATUS,
                    "Look up the user's plans: how much is left of their budgets, or the bills due this week and any overdue.",
                    mapOf("kind" to prop("string", "budget or bills"))
                ),
                tool(
                    PennyWiseTools.COMPARE_SPENDING,
                    "Compare the user's spending so far this month with last month, or this week with last week. The app works out the figures.",
                    mapOf(
                        "period" to prop("string", "month or week"),
                        "category" to prop("string", "One of the known category names, or empty for all spending"),
                    )
                ),
            )
        )
    }
}
