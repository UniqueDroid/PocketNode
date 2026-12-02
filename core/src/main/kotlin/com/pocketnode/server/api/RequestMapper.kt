package com.pocketnode.server.api

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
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
    if (tools != null && tools !is JsonNull && !(tools is JsonArray && tools.isEmpty())) {
        throw ApiError.badRequest("unsupported_parameter", "'tools' is not supported")
    }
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
    val mapped = messages.map { ChatMessage(it.role.toRole(), it.content.toText()) }
    if (mapped.last().role != Role.USER) {
        throw ApiError.badRequest("last_message_must_be_user", "The last message must have the role 'user'")
    }
    return GenerationRequest(
        messages = mapped,
        maxTokens = limit,
        sampling = Sampling(temperature, topP, topK),
        stop = stop.toStopList(),
    )
}

private fun String.toRole(): Role = when (this) {
    // Newer OpenAI SDKs send "developer" instead of "system".
    "system", "developer" -> Role.SYSTEM
    "user" -> Role.USER
    "assistant" -> Role.ASSISTANT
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
