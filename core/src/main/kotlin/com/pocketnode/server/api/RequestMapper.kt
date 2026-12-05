package com.pocketnode.server.api

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.parseStrictJsonOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_STOP_SEQUENCES = 4

/**
 * A validated request whose images are not resolved yet: [generation] has no images, [imageSources] holds the
 * images of each message (same index as `generation.messages`) for [ImageResolver].
 */
class ParsedChatRequest(val generation: GenerationRequest, val imageSources: List<List<ImageSource>>) {
    /** All images of the request, earlier messages included. */
    val imageCount: Int get() = imageSources.sumOf { it.size }
}

/** Validates the request and translates it for the engine. Throws [ApiError] with status 400. */
fun ChatCompletionRequest.toParsedRequest(): ParsedChatRequest {
    if (messages.isEmpty()) {
        throw ApiError.badRequest("messages_required", "'messages' must contain at least one message")
    }
    if (n != null && n != 1) {
        throw ApiError.badRequest("unsupported_parameter", "'n' must be 1")
    }
    val toolSpecs = tools.toToolSpecs()
    // Without tools there is nothing to choose: 'tool_choice' is ignored entirely, as before tool support.
    val choice = if (toolSpecs.isEmpty()) ToolChoiceSpec.Auto else toolChoice.toToolChoice(toolSpecs)
    val limit = maxCompletionTokens ?: maxTokens
    if (limit != null && limit < 0) {
        throw ApiError.badRequest("invalid_max_tokens", "The token limit must not be negative")
    }
    if (temperature != null && temperature !in 0.0..2.0) {
        throw ApiError.badRequest("invalid_sampling", "'temperature' must be between 0 and 2")
    }
    if (topP != null && topP !in 0.0..1.0) {
        throw ApiError.badRequest("invalid_sampling", "'top_p' must be between 0 and 1")
    }
    if (topK != null && topK < 1) {
        throw ApiError.badRequest("invalid_sampling", "'top_k' must be at least 1")
    }
    val (mapped, imageSources) = messages.toChatMessages()
    if (mapped.last().role != Role.USER && mapped.last().role != Role.TOOL) {
        throw ApiError.badRequest("last_message_must_be_user", "The last message must have the role 'user' or 'tool'")
    }
    val generation = GenerationRequest(
        messages = mapped,
        maxTokens = limit,
        sampling = Sampling(temperature, topP, topK),
        stop = stop.toStopList(),
        tools = toolSpecs,
        toolChoice = choice,
    )
    return ParsedChatRequest(generation, imageSources)
}

private val TOOL_NAME = Regex("^[a-zA-Z0-9_-]{1,64}$")

private fun invalidTool(message: String): Nothing = throw ApiError.badRequest("invalid_tool", message)

private fun JsonElement?.toToolSpecs(): List<ToolSpec> {
    if (this == null || this is JsonNull) return emptyList()
    val array = this as? JsonArray ?: invalidTool("'tools' must be an array")
    return array.map { entry ->
        val tool = entry as? JsonObject ?: invalidTool("Each tool must be an object")
        if (tool.stringOrNull("type") != "function") invalidTool("Only tools of type 'function' are supported")
        val function = tool["function"] as? JsonObject ?: invalidTool("A tool needs a 'function' object")
        val name = function.stringOrNull("name")
        if (name == null || !TOOL_NAME.matches(name)) {
            invalidTool("A tool name must match [a-zA-Z0-9_-] and be 1 to 64 characters long")
        }
        val parameters = function["parameters"]
        if (parameters != null && parameters !is JsonNull && parameters !is JsonObject) {
            invalidTool("'parameters' of tool '$name' must be a JSON object")
        }
        ToolSpec(
            name = name,
            description = function.stringOrNull("description"),
            parametersJson = (parameters as? JsonObject)?.toString(),
        )
    }
}

private fun JsonElement?.toToolChoice(tools: List<ToolSpec>): ToolChoiceSpec {
    fun invalid(message: String): Nothing = throw ApiError.badRequest("invalid_tool_choice", message)
    val choice = when {
        this == null || this is JsonNull -> ToolChoiceSpec.Auto
        this is JsonPrimitive && isString -> when (content) {
            "auto" -> ToolChoiceSpec.Auto
            "none" -> ToolChoiceSpec.None
            "required" -> ToolChoiceSpec.Required
            else -> invalid("'tool_choice' must be 'auto', 'none', 'required' or a function object")
        }
        this is JsonObject -> {
            if (stringOrNull("type") != "function") invalid("'tool_choice' of this type is not supported")
            val name = (this["function"] as? JsonObject)?.stringOrNull("name")
                ?: invalid("'tool_choice' needs a function name")
            ToolChoiceSpec.Function(name)
        }
        else -> invalid("'tool_choice' must be a string or an object")
    }
    if (choice is ToolChoiceSpec.Function && tools.none { it.name == choice.name }) {
        invalid("'tool_choice' names the function '${choice.name}', which is not in 'tools'")
    }
    return choice
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The messages for the engine and, per message, its image parts (only user messages may have any). */
private fun List<MessageDto>.toChatMessages(): Pair<List<ChatMessage>, List<List<ImageSource>>> {
    // Names of the calls seen so far, so that a tool message finds the function it answers.
    val callNames = mutableMapOf<String, String>()
    val images = mutableListOf<List<ImageSource>>()
    val messages = map { dto ->
        val role = dto.role.toRole()
        // Tool results and assistant messages with calls may come without content.
        val contentOptional = role == Role.TOOL || (role == Role.ASSISTANT && !dto.toolCalls.isNullOrEmpty())
        val content = if (contentOptional && (dto.content == null || dto.content is JsonNull)) NO_CONTENT else dto.content.toContent()
        if (role != Role.USER && content.images.isNotEmpty()) {
            throw ApiError.badRequest("image_not_allowed_here", "Images are only allowed in user messages, not in '${dto.role}' messages")
        }
        images += content.images
        when {
            role == Role.ASSISTANT && !dto.toolCalls.isNullOrEmpty() -> {
                val calls = dto.toolCalls.map { call ->
                    val function = call.function
                    val name = function?.name
                    if (call.type != null && call.type != "function") invalidTool("Only tool calls of type 'function' are supported")
                    if (name == null || !TOOL_NAME.matches(name)) invalidTool("A tool call needs a valid function name")
                    val id = call.id?.takeIf { it.isNotEmpty() }
                        ?: throw ApiError.badRequest("invalid_tool_call", "A tool call needs an id")
                    ToolCall(id, name, function.arguments.toArgumentsJson())
                }
                calls.forEach { callNames[it.id] = it.name }
                ChatMessage(Role.ASSISTANT, content.text, toolCalls = calls)
            }
            role == Role.TOOL -> {
                val id = dto.toolCallId
                val name = id?.let(callNames::get)
                    ?: throw ApiError.badRequest(
                        "invalid_tool_call_id",
                        "'tool_call_id' ${id?.let { "'$it' " } ?: ""}does not match a tool call of an earlier assistant message",
                    )
                ChatMessage(Role.TOOL, content.text, toolCallId = id, toolName = name)
            }
            else -> ChatMessage(role, content.text)
        }
    }
    return messages to images
}

/**
 * Arguments are kept as a JSON string holding a JSON object (OpenAI semantics): strings must contain one and pass
 * through, an object given directly is written out, nothing (or a blank string) becomes `{}`. Anything else is a 400.
 */
private fun JsonElement?.toArgumentsJson(): String {
    fun invalid(): Nothing =
        throw ApiError.badRequest("invalid_tool_call", "'arguments' of a tool call must be a JSON object encoded as a string")
    return when {
        this == null || this is JsonNull -> "{}"
        this is JsonPrimitive && isString -> content.ifBlank { "{}" }.also { if (parseStrictJsonOrNull(it) !is JsonObject) invalid() }
        this is JsonObject -> toString()
        else -> invalid()
    }
}

private fun String.toRole(): Role = when (this) {
    // Newer OpenAI SDKs send "developer" instead of "system".
    "system", "developer" -> Role.SYSTEM
    "user" -> Role.USER
    "assistant" -> Role.ASSISTANT
    "tool" -> Role.TOOL
    else -> throw ApiError.badRequest("unsupported_role", "The role '$this' is not supported")
}

/** The text of a message (text parts joined with newlines) and its images in order. */
private class Content(val text: String, val images: List<ImageSource>)

private val NO_CONTENT = Content("", emptyList())

private fun JsonElement?.toContent(): Content {
    fun unsupported(): Nothing = throw ApiError.badRequest(
        "unsupported_content",
        "'content' must be a string or an array of 'text' and 'image_url' parts",
    )
    return when {
        this is JsonPrimitive && isString -> Content(content, emptyList())
        this is JsonArray -> {
            val texts = mutableListOf<String>()
            val images = mutableListOf<ImageSource>()
            for (part in this) {
                val obj = part as? JsonObject ?: unsupported()
                when (obj.stringOrNull("type")) {
                    "text" -> texts += obj.stringOrNull("text") ?: unsupported()
                    "image_url" -> images += obj["image_url"].toImageSource()
                    else -> unsupported()
                }
            }
            Content(texts.joinToString("\n"), images)
        }
        else -> unsupported()
    }
}

/** `image_url` is `{"url": …, "detail": …}` (OpenAI; `detail` is ignored) or, leniently, the URL string itself. */
private fun JsonElement?.toImageSource(): ImageSource {
    val url = when (this) {
        is JsonObject -> stringOrNull("url")
        is JsonPrimitive -> content.takeIf { isString }
        else -> null
    } ?: throw ApiError.badRequest("unsupported_image", "An 'image_url' part needs a 'url' string")
    return parseImageUrl(url)
}

private fun JsonElement?.toStopList(): List<String> {
    fun invalid(): Nothing = throw ApiError.badRequest(
        "invalid_stop",
        "'stop' must be a string or an array of at most $MAX_STOP_SEQUENCES strings",
    )
    val raw = when {
        this == null || this is JsonNull -> emptyList()
        this is JsonPrimitive && isString -> listOf(content)
        this is JsonArray -> map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: invalid() }
        else -> invalid()
    }
    if (raw.size > MAX_STOP_SEQUENCES) invalid()
    return raw.filter { it.isNotEmpty() }
}
