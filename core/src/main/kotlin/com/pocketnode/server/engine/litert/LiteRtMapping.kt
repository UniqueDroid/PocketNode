package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.isJsonNumber
import com.pocketnode.server.engine.newToolCallId
import com.pocketnode.server.engine.parseStrictJsonOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal
import kotlin.random.Random

/**
 * A request split the way LiteRT-LM needs it: system instruction, history, the new message, tools.
 * Pure data; [RealLiteRtRuntime] only translates it into LiteRT-LM objects.
 */
data class ConversationPlan(
    /** All system messages, joined with a blank line. */
    val systemInstruction: String?,
    /** All messages except system messages and the last message, in order. */
    val history: List<LiteRtMessageSpec>,
    /** The message that is sent to start the generation. */
    val last: LastMessage,
    val sampler: SamplerValues,
    val maxOutputTokens: Int?,
    /** The client's tools. Empty for plain chat requests and for `tool_choice: none`. */
    val tools: List<ToolSpec> = emptyList(),
    /**
     * `null` exactly when [tools] is empty: the engine then uses its default, as before tool support existed.
     * Never [ToolChoiceSpec.None]: that choice is planned as "no tools".
     */
    val toolChoice: ToolChoiceSpec? = null,
) {
    /** The same conversation without tools, used when the engine rejects them. */
    fun withoutTools(): ConversationPlan = copy(tools = emptyList(), toolChoice = null)
}

data class SamplerValues(val topK: Int, val topP: Double, val temperature: Double, val seed: Int)

/** The message that starts the generation. */
sealed interface LastMessage {
    data class User(val text: String) : LastMessage

    /** The result of the tool call [name]; [content] is the client's raw `content` string. */
    data class ToolResult(val name: String, val content: String) : LastMessage
}

/** Describes one LiteRT-LM message without touching LiteRT-LM classes. */
data class LiteRtMessageSpec(
    val kind: Kind,
    val text: String,
    /** Only on [Kind.MODEL]. */
    val toolCalls: List<LiteRtToolCallSpec> = emptyList(),
    /** Only on [Kind.TOOL]. */
    val toolResponse: LiteRtToolResponseSpec? = null,
) {
    enum class Kind { USER, MODEL, SYSTEM, TOOL }
}

/** A tool call as LiteRT-LM holds it: arguments as a map of plain Kotlin values (Map, List, String, Number, Boolean, null). */
data class LiteRtToolCallSpec(val name: String, val arguments: Map<String, Any?>)

/** A tool result as LiteRT-LM holds it: [value] is a Map, List, String, Number or Boolean. */
data class LiteRtToolResponseSpec(val name: String, val value: Any)

private const val DEFAULT_TOP_K = 40
private const val DEFAULT_TOP_P = 0.95
private const val DEFAULT_TEMPERATURE = 1.0

/**
 * Throws [IllegalArgumentException] if the last message is neither from the user nor a tool result.
 * Every request gets a new seed, otherwise the same question would always produce the same answer.
 *
 * Several tool results at the end (answers to parallel calls): all but the last go into the history as tool messages,
 * the last one is sent. Every tool result thus stays a message of its own, as in the client's history.
 */
fun GenerationRequest.toConversationPlan(nextSeed: () -> Int = { Random.nextInt(1, Int.MAX_VALUE) }): ConversationPlan {
    val last = messages.lastOrNull()
    require(last != null && (last.role == Role.USER || last.role == Role.TOOL)) {
        "The last message must have the role 'user' or 'tool'"
    }
    val lastMessage = when (last.role) {
        Role.TOOL -> LastMessage.ToolResult(
            requireNotNull(last.toolName) { "A tool message needs the name of the tool it answers" },
            last.text,
        )
        else -> LastMessage.User(last.text)
    }
    // LiteRT-LM 0.20.0's ToolChoice.None does not stop the model from calling tools (Gemma 4 E2B still called one),
    // so 'none' offers no tools at all: the model answers as text.
    val offered = if (toolChoice == ToolChoiceSpec.None) emptyList() else tools
    val system = messages.filter { it.role == Role.SYSTEM }.map { it.text }
    val history = messages.dropLast(1).filter { it.role != Role.SYSTEM }.map { it.toMessageSpec() }
    // Sampling is applied even without client values: LiteRT-LM's defaults use a fixed seed,
    // so the same question would always give the same answer. temperature 1.0 matches the OpenAI default.
    val sampler = SamplerValues(
        topK = sampling.topK ?: DEFAULT_TOP_K,
        topP = sampling.topP ?: DEFAULT_TOP_P,
        temperature = sampling.temperature ?: DEFAULT_TEMPERATURE,
        seed = nextSeed(),
    )
    return ConversationPlan(
        systemInstruction = system.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
        history = history,
        last = lastMessage,
        sampler = sampler,
        maxOutputTokens = maxTokens,
        tools = offered,
        toolChoice = if (offered.isEmpty()) null else toolChoice,
    )
}

private fun ChatMessage.toMessageSpec(): LiteRtMessageSpec = when (role) {
    Role.USER -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, text)
    Role.SYSTEM -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.SYSTEM, text)
    Role.ASSISTANT -> LiteRtMessageSpec(
        LiteRtMessageSpec.Kind.MODEL,
        text,
        toolCalls = toolCalls.map { LiteRtToolCallSpec(it.name, argumentsToMap(it.argumentsJson)) },
    )
    Role.TOOL -> toolResultSpec(toolName.orEmpty(), text)
}

fun LastMessage.toMessageSpec(): LiteRtMessageSpec = when (this) {
    is LastMessage.User -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, text)
    is LastMessage.ToolResult -> toolResultSpec(name, content)
}

private fun toolResultSpec(name: String, content: String) =
    LiteRtMessageSpec(LiteRtMessageSpec.Kind.TOOL, "", toolResponse = LiteRtToolResponseSpec(name, toolResponseValue(content)))

/**
 * The tool result as the engine gets it: the parsed JSON value if [content] is JSON, otherwise the string itself.
 * JSON `null` is passed as the text "null", the engine needs a value.
 */
fun toolResponseValue(content: String): Any {
    val element = parseStrictJsonOrNull(content) ?: return content
    return element.toKotlinValue() ?: content
}

/** Arguments of a call in the history. Anything but a JSON object (which the API layer never lets through) becomes `{}`. */
private fun argumentsToMap(json: String): Map<String, Any?> {
    val element = parseStrictJsonOrNull(json) as? JsonObject ?: return emptyMap()
    @Suppress("UNCHECKED_CAST")
    return element.toKotlinValue() as Map<String, Any?>
}

private fun JsonElement.toKotlinValue(): Any? = when (this) {
    is JsonNull -> null
    is JsonObject -> entries.associateTo(LinkedHashMap()) { (key, value) -> key to value.toKotlinValue() }
    is JsonArray -> map { it.toKotlinValue() }
    is JsonPrimitive -> when {
        isString -> content
        booleanOrNull != null -> booleanOrNull
        // Integers as Long, other numbers as Double; what fits neither stays exact as BigDecimal.
        else -> content.toLongOrNull() ?: content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: BigDecimal(content)
    }
}

/** Empty schema for tools without `parameters`: templates read the key, so it is always present. */
private val EMPTY_PARAMETERS = JsonObject(mapOf("type" to JsonPrimitive("object"), "properties" to JsonObject(emptyMap())))

/**
 * The description LiteRT-LM's `OpenApiTool` expects: the OpenAI `function` object `{"name","description","parameters"}`.
 * `description` and `parameters` are always present (empty defaults), so model templates never miss a key.
 */
fun ToolSpec.toToolDescriptionJson(): String = buildJsonObject {
    put("name", name)
    put("description", description.orEmpty())
    put("parameters", parametersJson?.let { parseStrictJsonOrNull(it) as? JsonObject } ?: EMPTY_PARAMETERS)
}.toString()

/** A call the model made, with a fresh id and its arguments as a JSON string. */
fun LiteRtToolCallSpec.toToolCall(random: Random = Random.Default): ToolCall =
    ToolCall(newToolCallId(random), name, argumentsToJson(arguments))

/**
 * Writes the engine's argument map as JSON. Always valid JSON: values that have no JSON form
 * (NaN, infinite numbers, unknown number types with odd text, other objects) are written as strings.
 */
fun argumentsToJson(arguments: Map<String, Any?>): String = arguments.toJsonElement().toString()

private fun Any?.toJsonElement(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is String -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Number -> toString().let { text -> if (isJsonNumber(text)) JsonPrimitive(this) else JsonPrimitive(text) }
    is Map<*, *> -> JsonObject(entries.associate { (key, value) -> key.toString() to value.toJsonElement() })
    is Iterable<*> -> JsonArray(map { it.toJsonElement() })
    is Array<*> -> JsonArray(map { it.toJsonElement() })
    else -> JsonPrimitive(toString())
}

/**
 * The engine rejected the tools of a request, recognised by [isToolRejectionMessage].
 * The backend answers the request again without tools.
 */
class ToolsRejectedException(message: String, cause: Throwable?) : RuntimeException(message, cause)

/**
 * Error messages of LiteRT-LM 0.20.0 (strings in liblitertlm_jni.so) that mean "this model cannot do this tool request":
 * - `tool_choice other than "auto" requires LLGuidance tool call constraints` – `required`/forced function without
 *   constrained decoding in the build;
 * - `Constrained decoding is not supported for …` – the model family has no constrained decoding (e.g. LFM2);
 * - `Failed to parse [JSON |Python ]tool calls…` and `Tool calls must be an array.` – the model wrote a tool call the
 *   engine cannot read.
 * 0.20.0 has no dedicated "template does not support tools" error: a chat template without tool support simply
 * ignores the tools, and the model answers as text. Errors about malformed tool definitions
 * ("tools must be an array", "Tool name is required") are bugs on our side and deliberately not matched.
 */
fun isToolRejectionMessage(message: String?): Boolean {
    if (message.isNullOrEmpty()) return false
    return TOOL_REJECTIONS.any { it.containsMatchIn(message) }
}

private val TOOL_REJECTIONS = listOf(
    Regex("""tool_choice other than "auto" requires"""),
    Regex("""Constrained decoding is not supported for"""),
    Regex("""Failed to parse (\w+ )?tool calls"""),
    Regex("""Tool calls must be an array"""),
)
