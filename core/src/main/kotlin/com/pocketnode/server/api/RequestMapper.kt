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

/** Validates the request and translates it for the engine. Throws [ApiError] with status 400. */
fun ChatCompletionRequest.toGenerationRequest(): GenerationRequest {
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
    val mapped = messages.toChatMessages()
    if (mapped.last().role != Role.USER && mapped.last().role != Role.TOOL) {
        throw ApiError.badRequest("last_message_must_be_user", "The last message must have the role 'user' or 'tool'")
    }
    return GenerationRequest(
        messages = mapped,
        maxTokens = limit,
        sampling = Sampling(temperature, topP, topK),
        stop = stop.toStopList(),
        tools = toolSpecs,
        toolChoice = choice,
    )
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

private fun List<MessageDto>.toChatMessages(): List<ChatMessage> {
    // Names of the calls seen so far, so that a tool message finds the function it answers.
    val callNames = mutableMapOf<String, String>()
    return map { dto ->
        val role = dto.role.toRole()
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
                val text = if (dto.content == null || dto.content is JsonNull) "" else dto.content.toText()
                ChatMessage(Role.ASSISTANT, text, toolCalls = calls)
            }
            role == Role.TOOL -> {
                val id = dto.toolCallId
                val name = id?.let(callNames::get)
                    ?: throw ApiError.badRequest(
                        "invalid_tool_call_id",
                        "'tool_call_id' ${id?.let { "'$it' " } ?: ""}does not match a tool call of an earlier assistant message",
                    )
                ChatMessage(Role.TOOL, if (dto.content == null || dto.content is JsonNull) "" else dto.content.toText(), toolCallId = id, toolName = name)
            }
            else -> ChatMessage(role, dto.content.toText())
        }
    }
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

private fun JsonElement?.toText(): String {
    fun unsupported(): Nothing =
        throw ApiError.badRequest("unsupported_content", "'content' must be text (string or text parts)")
    return when {
        this is JsonPrimitive && isString -> content
        this is JsonArray -> joinToString("\n") { part ->
            val obj = part as? JsonObject ?: unsupported()
            val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (type != "text" || text == null) unsupported()
            text
        }
        else -> unsupported()
    }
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
