package com.pocketnode.server.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/** True if [text] is a JSON number literal as RFC 8259 defines it. */
fun isJsonNumber(text: String): Boolean = JSON_NUMBER.matches(text)

/**
 * Parses [text] as standard JSON, or returns `null` if it is not valid JSON.
 * kotlinx.serialization accepts unquoted words such as `sunny` as literals; they are rejected here.
 */
fun parseStrictJsonOrNull(text: String): JsonElement? {
    val element = try {
        Json.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        // Malformed JSON is reported as SerializationException, a subclass of IllegalArgumentException.
        return null
    }
    return element.takeIf { it.isStrictJson() }
}

private fun JsonElement.isStrictJson(): Boolean = when (this) {
    is JsonNull -> true
    is JsonObject -> values.all { it.isStrictJson() }
    is JsonArray -> all { it.isStrictJson() }
    is JsonPrimitive -> isString || content == "true" || content == "false" || isJsonNumber(content)
}
