package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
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
    /**
     * The bytes of every image of the request, by SHA-256. Messages refer to images by hash only, so what a kept
     * conversation stores holds no image bytes; the bytes live as long as this plan (one request).
     */
    val images: Map<String, ImageInput> = emptyMap(),
    /**
     * The chat template the conversation uses instead of the model's own; `null` uses the model's. Set to
     * [chatMlFallbackTemplate] when the engine cannot apply the model's template.
     */
    val chatTemplate: String? = null,
) {
    /** The same conversation without tools and with a new [seed], used when the engine rejects the tools. */
    fun withoutTools(seed: Int): ConversationPlan =
        copy(tools = emptyList(), toolChoice = null, sampler = sampler.copy(seed = seed, seedRequested = false))
}

data class SamplerValues(
    val topK: Int,
    val topP: Double,
    val temperature: Double,
    val seed: Int,
    /**
     * Whether the client asked for [seed]. Only then is the seed part of the conversation-reuse key.
     * Requests carry no seed yet (the API does not read one), so [toConversationPlan] always sets `false`.
     */
    val seedRequested: Boolean = false,
)

/** The message that starts the generation. */
sealed interface LastMessage {
    /** [imageHashes]: the message's images (SHA-256, client order), sent before [text]; bytes in [ConversationPlan.images]. */
    data class User(val text: String, val imageHashes: List<String> = emptyList()) : LastMessage

    /** The results of the calls of the last assistant message (several for parallel calls), in client order. */
    data class ToolResults(val results: List<ClientToolResult>) : LastMessage
}

/** The result of the tool call [name]; [content] is the client's raw `content` string. */
data class ClientToolResult(val name: String, val content: String)

/** Describes one LiteRT-LM message without touching LiteRT-LM classes. */
data class LiteRtMessageSpec(
    val kind: Kind,
    val text: String,
    /** Only on [Kind.MODEL]. */
    val toolCalls: List<LiteRtToolCallSpec> = emptyList(),
    /** Only on [Kind.TOOL]: all results of one run of consecutive tool messages. */
    val toolResponses: List<LiteRtToolResponseSpec> = emptyList(),
    /** Only on [Kind.USER]: SHA-256 of each image, in client order; they go before [text]. Bytes in [ConversationPlan.images]. */
    val imageHashes: List<String> = emptyList(),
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
 * Consecutive tool messages (the answers to one set of parallel calls) become ONE LiteRT tool message with one
 * response per result, in the history and as the last message. LiteRT-LM's own `Conversation.handleToolCalls` sends
 * parallel results the same way, so the model's chat template sees them as it was trained to.
 * [onWarning] receives problems that are repaired instead of rejected (the backend logs them).
 */
fun GenerationRequest.toConversationPlan(
    onWarning: (String) -> Unit = {},
    // Last, so that a trailing lambda in tests is the seed source.
    nextSeed: () -> Int = { Random.nextInt(1, Int.MAX_VALUE) },
): ConversationPlan {
    val last = messages.lastOrNull()
    require(last != null && (last.role == Role.USER || last.role == Role.TOOL)) {
        "The last message must have the role 'user' or 'tool'"
    }
    // The last message is the trailing run of tool results, or the last user message.
    val trailingTools = if (last.role == Role.TOOL) messages.takeLastWhile { it.role == Role.TOOL } else emptyList()
    val lastMessage = if (trailingTools.isEmpty()) {
        LastMessage.User(last.text, last.images.map { it.sha256 })
    } else {
        LastMessage.ToolResults(
            trailingTools.map {
                ClientToolResult(requireNotNull(it.toolName) { "A tool message needs the name of the tool it answers" }, it.text)
            },
        )
    }
    val sentCount = if (trailingTools.isEmpty()) 1 else trailingTools.size
    // LiteRT-LM 0.20.0's ToolChoice.None does not stop the model from calling tools (Gemma 4 E2B still called one),
    // so 'none' offers no tools at all: the model answers as text.
    val offered = if (toolChoice == ToolChoiceSpec.None) emptyList() else tools
    val system = messages.filter { it.role == Role.SYSTEM }.map { it.text }
    val history = messages.dropLast(sentCount).filter { it.role != Role.SYSTEM }.toMessageSpecs(onWarning)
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
        images = messages.flatMap { it.images }.associateBy { it.sha256 },
    )
}

/** Maps the history; every run of consecutive tool messages becomes one tool message. */
private fun List<ChatMessage>.toMessageSpecs(onWarning: (String) -> Unit): List<LiteRtMessageSpec> {
    val specs = mutableListOf<LiteRtMessageSpec>()
    val pendingResults = mutableListOf<ClientToolResult>()
    fun flushResults() {
        if (pendingResults.isNotEmpty()) specs += toolResultsSpec(pendingResults.toList())
        pendingResults.clear()
    }
    for (message in this) {
        if (message.role == Role.TOOL) {
            pendingResults += ClientToolResult(message.toolName.orEmpty(), message.text)
            continue
        }
        flushResults()
        specs += when (message.role) {
            Role.USER -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, message.text, imageHashes = message.images.map { it.sha256 })
            Role.SYSTEM -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.SYSTEM, message.text)
            else -> LiteRtMessageSpec(
                LiteRtMessageSpec.Kind.MODEL,
                message.text,
                toolCalls = message.toolCalls.map { LiteRtToolCallSpec(it.name, argumentsToMap(it, onWarning)) },
            )
        }
    }
    flushResults()
    return specs
}

fun LastMessage.toMessageSpec(): LiteRtMessageSpec = when (this) {
    is LastMessage.User -> LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, text, imageHashes = imageHashes)
    is LastMessage.ToolResults -> toolResultsSpec(results)
}

private fun toolResultsSpec(results: List<ClientToolResult>) = LiteRtMessageSpec(
    LiteRtMessageSpec.Kind.TOOL,
    "",
    toolResponses = results.map { LiteRtToolResponseSpec(it.name, toolResponseValue(it.content)) },
)

/**
 * The tool result as the engine gets it: the parsed JSON value if [content] is JSON, otherwise the string itself.
 * JSON `null` is passed as the text "null", the engine needs a value.
 */
fun toolResponseValue(content: String): Any {
    val element = parseStrictJsonOrNull(content) ?: return content
    return element.toKotlinValue() ?: content
}

/**
 * Arguments of a call in the history. Anything but a JSON object (which the API layer never lets through)
 * becomes `{}` and is reported through [onWarning].
 */
private fun argumentsToMap(call: ToolCall, onWarning: (String) -> Unit): Map<String, Any?> {
    val element = parseStrictJsonOrNull(call.argumentsJson) as? JsonObject ?: run {
        onWarning("Arguments of the tool call '${call.name}' in the history are not a JSON object; sent as {}")
        return emptyMap()
    }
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

internal fun Any?.toJsonElement(): JsonElement = when (this) {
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
