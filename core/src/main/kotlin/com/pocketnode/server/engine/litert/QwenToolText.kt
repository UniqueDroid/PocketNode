package com.pocketnode.server.engine.litert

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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File

/*
 * Tool calling for Qwen3.5 as plain text. The Qwen3.5 files for LiteRT-LM have a chat template that ignores tools, and
 * LiteRT-LM 0.20 cannot parse the model's XML calls when the original template is used. So PocketNode writes the tool
 * part of Qwen's original template into the system message itself and reads the calls from the answer. The engine sees
 * an ordinary chat without tools.
 */

/** Whether the model file is a Qwen3.5 (files are named like `Qwen3.5-2B_int8_….litertlm`). */
fun isQwen35(path: String): Boolean = File(path).name.startsWith("Qwen3.5", ignoreCase = true)

private const val CALL_START = "<tool_call>"
private const val CALL_END = "</tool_call>"

/** Word for word from Qwen3.5's chat template: the model was trained on exactly this text. */
private const val CALL_INSTRUCTIONS = """

If you choose to call a function ONLY reply in the following format with NO suffix:

<tool_call>
<function=example_function_name>
<parameter=example_parameter_1>
value_1
</parameter>
<parameter=example_parameter_2>
This is the value for the second parameter
that can span
multiple lines
</parameter>
</function>
</tool_call>

<IMPORTANT>
Reminder:
- Function calls MUST follow the specified format: an inner <function=...></function> block must be nested within <tool_call></tool_call> XML tags
- Required parameters MUST be specified
- You may provide optional reasoning for your function call in natural language BEFORE the function call, but NOT after
- If there is no function call available, answer the question like normal with your current knowledge and do not tell the user about function calls
</IMPORTANT>"""

/** Whether anything in the plan needs [withToolText]: offered tools, or calls and results of earlier turns. */
fun ConversationPlan.usesTools(): Boolean =
    tools.isNotEmpty() || last is LastMessage.ToolResults || history.any { it.toolCalls.isNotEmpty() || it.toolResponses.isNotEmpty() }

/** The same conversation with everything about tools as text; the engine is given no tools. */
fun ConversationPlan.withToolText(): ConversationPlan {
    val forced = when (val choice = toolChoice) {
        ToolChoiceSpec.Required -> "You MUST reply with a function call."
        is ToolChoiceSpec.Function -> "You MUST reply with a call of the function ${choice.name}."
        else -> null
    }
    val system = listOfNotNull(tools.takeIf { it.isNotEmpty() }?.let(::toolBlock), forced, systemInstruction?.trim()?.takeIf { it.isNotEmpty() })
    return copy(
        systemInstruction = system.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
        history = history.map { it.toToolText() },
        tools = emptyList(),
        toolChoice = null,
    )
}

private fun toolBlock(tools: List<ToolSpec>): String = tools.joinToString(
    separator = "\n",
    prefix = "# Tools\n\nYou have access to the following functions:\n\n<tools>\n",
    postfix = "\n</tools>$CALL_INSTRUCTIONS",
) { tool ->
    val function = checkNotNull(parseStrictJsonOrNull(tool.toToolDescriptionJson()))
    buildJsonObject {
        put("type", "function")
        put("function", function)
    }.spaced()
}

/** JSON with a space after commas and colons, as the template's `tojson` writes it. */
private fun JsonElement.spaced(): String = when (this) {
    is JsonObject -> entries.joinToString(", ", "{", "}") { (key, value) -> "${JsonPrimitive(key)}: ${value.spaced()}" }
    is JsonArray -> joinToString(", ", "[", "]") { it.spaced() }
    is JsonPrimitive -> toString()
}

/** Calls and results of a message as the text Qwen's template makes of them; other messages are unchanged. */
fun LiteRtMessageSpec.toToolText(): LiteRtMessageSpec = when {
    toolCalls.isNotEmpty() -> copy(
        text = (listOfNotNull(text.trim().takeIf { it.isNotEmpty() }?.plus("\n")) + toolCalls.map { it.toText() }).joinToString("\n"),
        toolCalls = emptyList(),
    )
    toolResponses.isNotEmpty() -> LiteRtMessageSpec(
        LiteRtMessageSpec.Kind.USER,
        toolResponses.joinToString("\n") { "<tool_response>\n${valueText(it.value)}\n</tool_response>" },
    )
    else -> this
}

private fun LiteRtToolCallSpec.toText(): String = buildString {
    append("$CALL_START\n<function=$name>\n")
    arguments.forEach { (key, value) -> append("<parameter=$key>\n${valueText(value)}\n</parameter>\n") }
    append("</function>\n$CALL_END")
}

private fun valueText(value: Any?): String = if (value is String) value else value.toJsonElement().spaced()

/**
 * Reads an answer piece by piece: [feed] returns what can go to the client now, [finish] the rest and the calls.
 * Text that may be the start of a call is held back, with the whitespace before it. A block that is no valid call of
 * one of the [tools] is ordinary text.
 */
class QwenToolParser(tools: List<ToolSpec>) {
    /** [malformed]: at least one block looked like a call but was not usable; it is part of the text. */
    class Result(val text: String, val calls: List<ToolCall>, val malformed: Boolean)

    /** Parameter schemas by tool name. */
    private val schemas: Map<String, JsonObject> = tools.associate { tool ->
        val parameters = tool.parametersJson?.let(::parseStrictJsonOrNull) as? JsonObject
        tool.name to (parameters?.get("properties") as? JsonObject ?: JsonObject(emptyMap()))
    }
    private val buffer = StringBuilder()
    private val calls = mutableListOf<ToolCall>()
    private var malformed = false

    fun feed(text: String): String {
        buffer.append(text)
        val out = StringBuilder()
        while (true) {
            val start = buffer.indexOf(CALL_START)
            if (start < 0) {
                val safe = safeLength()
                out.append(buffer, 0, safe)
                buffer.delete(0, safe)
                return out.toString()
            }
            val end = buffer.indexOf(CALL_END, start)
            if (end < 0) {
                // The text before the call goes out; the whitespace between them stays with the call.
                val textEnd = buffer.substring(0, start).trimEnd().length
                out.append(buffer, 0, textEnd)
                buffer.delete(0, textEnd)
                return out.toString()
            }
            val blockEnd = end + CALL_END.length
            out.append(take(start, blockEnd, buffer.substring(start + CALL_START.length, end)))
            buffer.delete(0, blockEnd)
        }
    }

    fun finish(): Result {
        val start = buffer.indexOf(CALL_START)
        // Small models sometimes stop right after </function>; anything shorter is a call that was cut off.
        val rest = when {
            start >= 0 -> take(start, buffer.length, buffer.substring(start + CALL_START.length))
            calls.isNotEmpty() && buffer.isBlank() -> ""
            else -> buffer.toString()
        }
        buffer.clear()
        return Result(rest, calls.toList(), malformed)
    }

    /** Records the call in [body] and returns the text before it, or the whole block as text if it is not a usable call. */
    private fun take(start: Int, blockEnd: Int, body: String): String {
        val call = parseCall(body)
        if (call == null) {
            malformed = true
            return buffer.substring(0, blockEnd)
        }
        calls += call
        return buffer.substring(0, start).trimEnd()
    }

    /** How much of the buffer is certainly not the start of a call or whitespace before one. */
    private fun safeLength(): Int {
        val partial = (minOf(CALL_START.length - 1, buffer.length) downTo 1).firstOrNull { buffer.endsWith(CALL_START.take(it)) } ?: 0
        return buffer.substring(0, buffer.length - partial).trimEnd().length
    }

    private fun parseCall(body: String): ToolCall? {
        val match = FUNCTION.matchEntire(body.trim()) ?: return null
        val name = match.groupValues[1].trim()
        val schema = schemas[name] ?: return null
        val parameters = match.groupValues[2]
        // Anything between the parameters means the block is not what it seems.
        if (PARAMETER.replace(parameters, "").isNotBlank()) return null
        val arguments = PARAMETER.findAll(parameters).associate { p ->
            val key = p.groupValues[1].trim()
            key to typed(p.groupValues[2], schema[key] as? JsonObject)
        }
        return ToolCall(newToolCallId(), name, JsonObject(arguments).toString())
    }
}

private val FUNCTION = Regex("""<function=([^>\n]+)>([\s\S]*)</function>""")

/** A value ends at the last `</parameter>` before the next parameter, so it may contain that text itself. */
private val PARAMETER = Regex("""<parameter=([^>\n]+)>\n?([\s\S]*?)\n?</parameter>\s*(?=<parameter=|\z)""")

/** The model writes every value as plain text; [schema] says what it is. What does not fit its type stays a string. */
private fun typed(text: String, schema: JsonObject?): JsonElement {
    val types = when (val type = schema?.get("type")) {
        is JsonPrimitive -> listOfNotNull(type.contentOrNull)
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        else -> (schema?.get("anyOf") as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull }
    }
    val trimmed = text.trim()
    for (type in types) {
        when (type) {
            "null" -> if (trimmed == "null" || trimmed == "None") return JsonNull
            "boolean" -> trimmed.lowercase().toBooleanStrictOrNull()?.let { return JsonPrimitive(it) }
            "integer", "number" -> if (isJsonNumber(trimmed)) return checkNotNull(parseStrictJsonOrNull(trimmed))
            "object" -> (parseStrictJsonOrNull(trimmed) as? JsonObject)?.let { return it }
            "array" -> (parseStrictJsonOrNull(trimmed) as? JsonArray)?.let { return it }
        }
    }
    return JsonPrimitive(text)
}
