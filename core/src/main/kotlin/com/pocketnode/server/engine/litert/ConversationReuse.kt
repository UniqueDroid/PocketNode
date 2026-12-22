package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.parseStrictJsonOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Everything of a conversation's set-up that must be equal for a kept LiteRT-LM conversation to be reused.
 * The messages themselves (text, images by hash, tool calls and results) are compared by [sameMessage].
 *
 * Invariant: the model id and the engine options (speculative decoding, YNNPACK) are deliberately not part of the key.
 * A kept conversation belongs to the loaded session, and every change of model or engine options goes through
 * `LiteRtLmBackend.load` (or `unload`), which calls `closeSession` and closes the kept conversation first: model switch,
 * option change, idle unload, optimization (`EngineManager.exclusive`). Engine options are only ever passed as
 * `InferenceBackend.load(…, options)`; nothing changes them on a loaded engine. Any new way to change the model or its
 * options must keep that path.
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

/**
 * What a kept conversation holds: its [key] and its messages (history, the sent message and the generated reply).
 * Images are recorded by their SHA-256 only ([LiteRtMessageSpec.imageHashes]); no image bytes are kept.
 */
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
    /** The previous answer carried channel content (reasoning) the client never receives, so it was not kept. */
    PREVIOUS_REASONING("previous answer had hidden reasoning"),
    /** There was no room for a side request next to the kept conversation, so that one was closed. */
    CLOSED_FOR_SIDE_REQUEST("kept conversation closed for a side request"),
    /** The engine refused to continue a kept conversation of the loaded model; nothing is kept until the next load. */
    REUSE_UNSUPPORTED("reuse not supported by this model"),
}

/** How the prompts of Open WebUI's background tasks (title, tags, follow-up questions) start. */
private const val TASK_MARKER = "### Task:"

/**
 * A request next to a chat instead of a turn of it: a single user message with a task prompt. It never continues a
 * conversation and nothing continues it, so it runs in its own conversation and the kept one stays for the chat.
 */
fun ConversationPlan.isSideRequest(): Boolean =
    history.isEmpty() && (last as? LastMessage.User)?.text?.startsWith(TASK_MARKER) == true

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
 * Role equal; text equal after trimming surrounding whitespace (clients trim answers); the same images (SHA-256) in
 * the same order (clients resend earlier images with every turn; any other image, a missing one or a new order means
 * the conversation saw something else); tool calls equal by name and canonical arguments JSON (ids are not part of a
 * spec: clients echo our ids or invent their own); tool results equal by name and parsed value.
 */
internal fun sameMessage(a: LiteRtMessageSpec, b: LiteRtMessageSpec): Boolean =
    a.kind == b.kind &&
        a.text.trim() == b.text.trim() &&
        a.imageHashes == b.imageHashes &&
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

/** Tokens per image: LiteRT-LM scales every image to ≈ 280 tokens (Gemma 4 E2B, measured); a little more on purpose. */
private const val IMAGE_TOKENS = 300

/**
 * A rough, generous token count for [message] (three characters per token; real tokenizers average about four
 * for English; [IMAGE_TOKENS] per image), used only to decide whether a kept conversation still has room.
 */
fun estimateTokens(message: LastMessage): Int {
    fun tokens(chars: Int) = (chars + 2) / 3
    val content = when (message) {
        is LastMessage.User -> tokens(message.text.length) + message.imageHashes.size * IMAGE_TOKENS
        // Every result carries its own markers (name, response wrapper).
        is LastMessage.ToolResults -> message.results.sumOf { tokens(it.name.length + it.content.length) + MESSAGE_OVERHEAD_TOKENS }
    }
    return content + MESSAGE_OVERHEAD_TOKENS
}
