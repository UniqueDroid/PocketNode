package com.pocketnode.server.api

import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.Usage
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Shared JSON configuration of the API: ignore unknown fields, omit `null` fields. */
val ApiJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

// ---- Request ----

@Serializable
data class ChatCompletionRequest(
    val model: String? = null,
    val messages: List<MessageDto> = emptyList(),
    val stream: Boolean = false,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
    val temperature: Double? = null,
    @SerialName("top_p") val topP: Double? = null,
    @SerialName("top_k") val topK: Int? = null,
    /** String or array of strings. */
    val stop: JsonElement? = null,
    val n: Int? = null,
    /** Array of `{"type":"function","function":{…}}`; validated in [toParsedRequest]. */
    val tools: JsonElement? = null,
    /** `"auto"`, `"none"`, `"required"` or `{"type":"function","function":{"name":…}}`. */
    @SerialName("tool_choice") val toolChoice: JsonElement? = null,
    @SerialName("stream_options") val streamOptions: StreamOptions? = null,
)

@Serializable
data class MessageDto(
    val role: String,
    val content: JsonElement? = null,
    /** Only on assistant messages that requested tool calls. */
    @SerialName("tool_calls") val toolCalls: List<RequestToolCall>? = null,
    /** Only on `tool` messages: the id of the call this message answers. */
    @SerialName("tool_call_id") val toolCallId: String? = null,
)

/** A tool call in the request history. Lenient: [arguments] may be a JSON string or an object. */
@Serializable
data class RequestToolCall(val id: String? = null, val type: String? = null, val function: RequestFunctionCall? = null)

@Serializable
data class RequestFunctionCall(val name: String? = null, val arguments: JsonElement? = null)

@Serializable
data class StreamOptions(@SerialName("include_usage") val includeUsage: Boolean = false)

// ---- Response ----

@Serializable
data class ChatCompletionResponse(
    val id: String,
    val `object`: String = "chat.completion",
    val created: Long,
    val model: String,
    val choices: List<Choice>,
    val usage: UsageDto? = null,
)

@Serializable
data class Choice(
    val index: Int = 0,
    val message: AssistantMessage,
    @SerialName("finish_reason") val finishReason: String,
)

/**
 * The answer message. With [toolCalls] and no text, `content` is written as an explicit `null`
 * (OpenAI clients expect the key); in every other case the output is the plain `{"role","content"}`.
 */
@Serializable(with = AssistantMessageSerializer::class)
data class AssistantMessage(
    val role: String = "assistant",
    val content: String?,
    val toolCalls: List<ToolCallDto> = emptyList(),
)

/** A tool call in a response. [arguments] is always a JSON string. */
@Serializable
data class ToolCallDto(val id: String, val type: String = "function", val function: FunctionCallDto)

@Serializable
data class FunctionCallDto(val name: String, val arguments: String)

/** A tool call in a stream delta; [index] identifies the call. */
@Serializable
data class DeltaToolCall(val index: Int, val id: String, val type: String = "function", val function: FunctionCallDto)

/** Wire shape of [AssistantMessage]. [content] is a [JsonElement] so that [JsonNull] survives `explicitNulls = false`. */
@Serializable
private class AssistantMessageWire(
    val role: String,
    val content: JsonElement? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolCallDto>? = null,
)

internal object AssistantMessageSerializer : KSerializer<AssistantMessage> {
    private val delegate = AssistantMessageWire.serializer()
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: AssistantMessage) {
        val hasCalls = value.toolCalls.isNotEmpty()
        val content = when {
            value.content != null && !(hasCalls && value.content.isEmpty()) -> JsonPrimitive(value.content)
            hasCalls -> JsonNull
            else -> JsonPrimitive("")
        }
        encoder.encodeSerializableValue(
            delegate,
            AssistantMessageWire(value.role, content, value.toolCalls.takeIf { hasCalls }),
        )
    }

    override fun deserialize(decoder: Decoder): AssistantMessage {
        val wire = decoder.decodeSerializableValue(delegate)
        return AssistantMessage(wire.role, (wire.content as? JsonPrimitive)?.takeIf { it.isString }?.content, wire.toolCalls.orEmpty())
    }
}

@Serializable
data class UsageDto(
    @SerialName("prompt_tokens") val promptTokens: Int,
    @SerialName("completion_tokens") val completionTokens: Int,
    @SerialName("total_tokens") val totalTokens: Int,
)

@Serializable
data class ChatCompletionChunk(
    val id: String,
    val `object`: String = "chat.completion.chunk",
    val created: Long,
    val model: String,
    val choices: List<ChunkChoice>,
    val usage: UsageDto? = null,
)

@Serializable
data class ChunkChoice(
    val index: Int = 0,
    val delta: Delta,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class Delta(
    val role: String? = null,
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<DeltaToolCall>? = null,
)

@Serializable
data class ModelList(val `object`: String = "list", val data: List<ModelItem>)

@Serializable
data class ModelItem(
    val id: String,
    val `object`: String = "model",
    val created: Long = 0,
    @SerialName("owned_by") val ownedBy: String = "pocketnode",
    /** Non-standard: `["vision"]` for a model that reads images; omitted otherwise. Clients that do not know it ignore it. */
    @SerialName("capabilities") val capabilities: List<String>? = null,
)

@Serializable
data class HealthResponse(
    /** `ok`, `loading`, `no_model` or `unavailable`. */
    val status: String,
    val model: String? = null,
    val accelerator: String? = null,
    val queue: Int = 0,
    val thermal: String? = null,
    /** Battery temperature in °C; omitted when unknown. */
    @SerialName("battery_c") val batteryC: Double? = null,
    /** Heat guard action: `admit`, `reject_new` or `abort_running`. Independent of [status]. */
    val heat: String = "admit",
    val version: String,
    /** Origin of the engine settings: `bundled`, `measured`, `none` or `optimizing`. */
    val profile: String? = null,
)

@Serializable
data class ErrorBody(val error: ErrorDetail)

/**
 * The OpenAI error fields, plus for `insufficient_memory` the model and both numbers (omitted otherwise), so a page can
 * show them in its own language.
 */
@Serializable
data class ErrorDetail(
    val message: String,
    val type: String,
    val code: String,
    val model: String? = null,
    @SerialName("required_mb") val requiredMb: Long? = null,
    @SerialName("available_mb") val availableMb: Long? = null,
)

// ---- Conversion ----

fun FinishReason.wireName(): String = when (this) {
    FinishReason.STOP -> "stop"
    FinishReason.LENGTH -> "length"
    FinishReason.TOOL_CALLS -> "tool_calls"
}

fun Usage.toDto(): UsageDto = UsageDto(promptTokens, completionTokens, promptTokens + completionTokens)

fun ToolCall.toDto(): ToolCallDto = ToolCallDto(id, function = FunctionCallDto(name, argumentsJson))
