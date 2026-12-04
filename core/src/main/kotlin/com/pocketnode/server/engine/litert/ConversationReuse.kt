package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.parseStrictJsonOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Everything of a conversation's set-up that must be equal for a kept LiteRT-LM conversation to be reused.
 * The model and its engine options are not part of it: the kept conversation belongs to the loaded session and is
 * closed whenever the session is (unload, model switch, option change, optimization).
 */
data class ReuseKey(
    val systemInstruction: String?,
    val tools: List<ToolSpec>,
    val topK: Int,
    val topP: Double,
    val temperature: Double,
    /** Only a seed the client asked for; a seed PocketNode picked at random would make every request differ. */
    val requestedSeed: Int?,
    val maxOutputTokens: Int?,
)

fun ConversationPlan.reuseKey(): ReuseKey = ReuseKey(
    systemInstruction = systemInstruction,
    tools = tools,
    topK = sampler.topK,
    topP = sampler.topP,
    temperature = sampler.temperature,
    requestedSeed = sampler.seed.takeIf { sampler.seedRequested },
    maxOutputTokens = maxOutputTokens,
)

/** What a kept conversation holds: its [key] and its messages (history, the sent message and the generated reply). */
data class KeptContent(val key: ReuseKey, val messages: List<LiteRtMessageSpec>)

/** Why a request starts a new conversation; [text] is used in the log line. */
enum class FreshReason(val text: String) {
    FIRST_REQUEST("first request"),
    DISABLED("reuse switched off"),
    SETTINGS_DIFFER("settings differ"),
    HISTORY_DIFFERS("history differs"),
    CONTEXT_FULL("context full"),
    TOKEN_COUNT_UNKNOWN("token count unknown"),
    PREVIOUS_UNFINISHED("previous request did not finish"),
}

sealed interface ReuseDecision {
    data class Fresh(val reason: FreshReason) : ReuseDecision

    /** Send only [newMessage] to the kept conversation. */
    data class Reuse(val newMessage: LastMessage) : ReuseDecision
}

/**
 * Whether [plan] continues the [kept] conversation: same key, and its history equals the kept messages message by
 * message (see [sameMessage]). Then only the plan's last message (a user message or a tool-result group) is new.
 * The context check needs the engine's token count and is done by the caller.
 */
fun decideReuse(kept: KeptContent?, plan: ConversationPlan, enabled: Boolean): ReuseDecision = when {
    !enabled -> ReuseDecision.Fresh(FreshReason.DISABLED)
    kept == null -> ReuseDecision.Fresh(FreshReason.FIRST_REQUEST)
    kept.key != plan.reuseKey() -> ReuseDecision.Fresh(FreshReason.SETTINGS_DIFFER)
    plan.history.size != kept.messages.size -> ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS)
    plan.history.indices.any { !sameMessage(kept.messages[it], plan.history[it]) } -> ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS)
    else -> ReuseDecision.Reuse(plan.last)
}

/**
 * Role equal; text equal after trimming surrounding whitespace (clients trim answers); tool calls equal by name and
 * canonical arguments JSON (ids are not part of a spec: clients echo our ids or invent their own); tool results equal
 * by name and parsed value.
 */
internal fun sameMessage(a: LiteRtMessageSpec, b: LiteRtMessageSpec): Boolean =
    a.kind == b.kind &&
        a.text.trim() == b.text.trim() &&
        a.toolCalls.size == b.toolCalls.size &&
        a.toolCalls.zip(b.toolCalls).all { (x, y) -> x.name == y.name && canonicalArguments(x.arguments) == canonicalArguments(y.arguments) } &&
        a.toolResponses == b.toolResponses

/** The arguments as JSON with the keys of every object sorted, so that key order does not matter. */
fun canonicalArguments(arguments: Map<String, Any?>): String =
    parseStrictJsonOrNull(argumentsToJson(arguments))?.sortedKeys()?.toString() ?: argumentsToJson(arguments)

private fun JsonElement.sortedKeys(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associateTo(LinkedHashMap()) { (key, value) -> key to value.sortedKeys() })
    is JsonArray -> JsonArray(map { it.sortedKeys() })
    else -> this
}

/** A call the model made, as a history spec: its arguments parsed back into the engine's map form. */
fun ToolCall.toToolCallSpec(): LiteRtToolCallSpec {
    val parsed = toolResponseValue(argumentsJson)
    @Suppress("UNCHECKED_CAST")
    return LiteRtToolCallSpec(name, parsed as? Map<String, Any?> ?: emptyMap())
}

/** Tokens the chat template adds around a message (role markers, turn ends); generous on purpose. */
private const val MESSAGE_OVERHEAD_TOKENS = 16

/**
 * A rough, generous token count for [message] (three characters per token; real tokenizers average about four
 * for English), used only to decide whether a kept conversation still has room.
 */
fun estimateTokens(message: LastMessage): Int {
    val chars = when (message) {
        is LastMessage.User -> message.text.length
        is LastMessage.ToolResults -> message.results.sumOf { it.name.length + it.content.length + MESSAGE_OVERHEAD_TOKENS }
    }
    return (chars + 2) / 3 + MESSAGE_OVERHEAD_TOKENS
}
