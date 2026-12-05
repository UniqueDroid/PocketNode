package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiteRtMappingTest {
    private fun user(text: String) = ChatMessage(Role.USER, text)
    private fun system(text: String) = ChatMessage(Role.SYSTEM, text)
    private fun assistant(text: String) = ChatMessage(Role.ASSISTANT, text)

    @Test
    fun `single user message`() {
        val plan = GenerationRequest(listOf(user("Hi"))).toConversationPlan { 7 }
        assertEquals(ConversationPlan(null, emptyList(), LastMessage.User("Hi"), SamplerValues(40, 0.95, 1.0, 7), null), plan)
    }

    @Test
    fun `system messages are joined`() {
        val plan = GenerationRequest(listOf(system("A"), user("Hi"), system("B"), user("And?"))).toConversationPlan()
        assertEquals("A\n\nB", plan.systemInstruction)
    }

    @Test
    fun `history keeps order and drops the last user message`() {
        val plan = GenerationRequest(
            listOf(system("S"), user("one"), assistant("two"), user("three"), assistant("four"), user("five")),
        ).toConversationPlan()
        assertEquals(
            listOf(
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "one"),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "two"),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "three"),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "four"),
            ),
            plan.history,
        )
        assertEquals(LastMessage.User("five"), plan.last)
    }

    @Test
    fun `no sampling values still samples with a fresh seed`() {
        val plan = GenerationRequest(listOf(user("Hi"))).toConversationPlan { 7 }
        assertEquals(SamplerValues(topK = 40, topP = 0.95, temperature = 1.0, seed = 7), plan.sampler)
    }

    @Test
    fun `requests without sampling values get different seeds`() {
        val request = GenerationRequest(listOf(user("Hi")))
        val seeds = List(10) { request.toConversationPlan().sampler.seed }.toSet()
        assertTrue(seeds.size > 1, "always the same seed: $seeds")
    }

    @Test
    fun `partial sampling is filled with defaults`() {
        val plan = GenerationRequest(listOf(user("Hi")), sampling = Sampling(temperature = 0.2)).toConversationPlan { 7 }
        assertEquals(SamplerValues(topK = 40, topP = 0.95, temperature = 0.2, seed = 7), plan.sampler)
    }

    @Test
    fun `full sampling is passed through`() {
        val plan = GenerationRequest(listOf(user("Hi")), sampling = Sampling(0.7, 0.8, 12)).toConversationPlan { 7 }
        assertEquals(SamplerValues(topK = 12, topP = 0.8, temperature = 0.7, seed = 7), plan.sampler)
    }

    @Test
    fun `maxTokens is passed through`() {
        assertEquals(64, GenerationRequest(listOf(user("Hi")), maxTokens = 64).toConversationPlan().maxOutputTokens)
    }

    @Test
    fun `last message from assistant throws`() {
        assertFailsWith<IllegalArgumentException> {
            GenerationRequest(listOf(user("Hi"), assistant("Hello"))).toConversationPlan()
        }
    }

    @Test
    fun `every request gets a fresh seed`() {
        val request = GenerationRequest(listOf(user("Hi")), sampling = Sampling(temperature = 1.0))
        val seeds = List(10) { request.toConversationPlan().sampler.seed }.toSet()
        assertTrue(seeds.size > 1, "always the same seed: $seeds")
    }

    // --- Tool calling ---

    private val weather = ToolSpec("get_weather", "Weather for a city", """{"type":"object","properties":{"city":{"type":"string"}}}""")
    private fun model(text: String, vararg calls: LiteRtToolCallSpec) = LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, text, calls.toList())
    private fun toolSpec(vararg responses: Pair<String, Any>) = LiteRtMessageSpec(
        LiteRtMessageSpec.Kind.TOOL,
        "",
        toolResponses = responses.map { (name, value) -> LiteRtToolResponseSpec(name, value) },
    )

    @Test
    fun `plan keeps tools and choice`() {
        val plan = GenerationRequest(listOf(user("Hi")), tools = listOf(weather), toolChoice = ToolChoiceSpec.Required)
            .toConversationPlan { 7 }
        assertEquals(listOf(weather), plan.tools)
        assertEquals(ToolChoiceSpec.Required, plan.toolChoice)
        val forced = GenerationRequest(listOf(user("Hi")), tools = listOf(weather), toolChoice = ToolChoiceSpec.Function("get_weather"))
            .toConversationPlan()
        assertEquals(ToolChoiceSpec.Function("get_weather"), forced.toolChoice)
    }

    @Test
    fun `tool choice none offers no tools`() {
        val request = GenerationRequest(listOf(user("Hi")), tools = listOf(weather), toolChoice = ToolChoiceSpec.None)
        val plan = request.toConversationPlan { 7 }
        assertEquals(GenerationRequest(listOf(user("Hi"))).toConversationPlan { 7 }, plan)
    }

    @Test
    fun `plan without tools is the plain chat plan`() {
        // Pins the no-tools path: no tool list, no tool choice (LiteRT's default), text-only history entries.
        val plan = GenerationRequest(
            listOf(system("S"), user("one"), assistant("two"), user("three")),
            toolChoice = ToolChoiceSpec.Required,
        ).toConversationPlan { 7 }
        assertEquals(
            ConversationPlan(
                systemInstruction = "S",
                history = listOf(LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "one"), model("two")),
                last = LastMessage.User("three"),
                sampler = SamplerValues(40, 0.95, 1.0, 7),
                maxOutputTokens = null,
                tools = emptyList(),
                toolChoice = null,
            ),
            plan,
        )
        assertTrue(plan.history.all { it.toolCalls.isEmpty() && it.toolResponses.isEmpty() })
    }

    @Test
    fun `history maps assistant tool calls and tool results`() {
        val plan = GenerationRequest(
            listOf(
                user("Weather?"),
                ChatMessage(
                    Role.ASSISTANT,
                    "Let me check.",
                    toolCalls = listOf(
                        ToolCall("call_1", "get_weather", """{"city":"Berlin","days":[1,2],"opts":{"metric":true,"note":null}}"""),
                    ),
                ),
                ChatMessage(Role.TOOL, """{"temp":21.5,"sky":"sunny"}""", toolCallId = "call_1", toolName = "get_weather"),
                assistant("It is sunny."),
                user("Thanks"),
            ),
            tools = listOf(weather),
        ).toConversationPlan()
        assertEquals(
            listOf(
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Weather?"),
                model(
                    "Let me check.",
                    LiteRtToolCallSpec(
                        "get_weather",
                        mapOf("city" to "Berlin", "days" to listOf(1L, 2L), "opts" to mapOf("metric" to true, "note" to null)),
                    ),
                ),
                toolSpec("get_weather" to mapOf("temp" to 21.5, "sky" to "sunny")),
                model("It is sunny."),
            ),
            plan.history,
        )
        assertEquals(LastMessage.User("Thanks"), plan.last)
    }

    @Test
    fun `tool call arguments that are not a JSON object become an empty map and warn`() {
        val warnings = mutableListOf<String>()
        fun argsOf(json: String) = GenerationRequest(
            listOf(user("a"), ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("c", "f", json))), user("b")),
            tools = listOf(ToolSpec("f", null, null)),
        ).toConversationPlan(onWarning = { warnings += it }).history[1].toolCalls.single().arguments
        assertEquals(emptyMap(), argsOf("[1,2]"))
        assertEquals(emptyMap(), argsOf("not json"))
        assertEquals(emptyMap(), argsOf("null"))
        assertEquals(3, warnings.size)
        assertTrue(warnings.all { "'f'" in it }, warnings.toString())
        assertEquals(mapOf("x" to 1L), argsOf("""{"x":1}"""))
        assertEquals(3, warnings.size)
    }

    @Test
    fun `last tool result becomes the new message`() {
        val plan = GenerationRequest(
            listOf(
                user("Weather?"),
                ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("call_1", "get_weather", """{"city":"Berlin"}"""))),
                ChatMessage(Role.TOOL, "sunny", toolCallId = "call_1", toolName = "get_weather"),
            ),
            tools = listOf(weather),
        ).toConversationPlan()
        assertEquals(LastMessage.ToolResults(listOf(ClientToolResult("get_weather", "sunny"))), plan.last)
        assertEquals(
            listOf(
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Weather?"),
                model("", LiteRtToolCallSpec("get_weather", mapOf("city" to "Berlin"))),
            ),
            plan.history,
        )
        assertEquals(toolSpec("get_weather" to "sunny"), plan.last.toMessageSpec())
        assertEquals(LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Hi"), LastMessage.User("Hi").toMessageSpec())
    }

    @Test
    fun `several trailing tool results are sent as one tool message`() {
        val plan = GenerationRequest(
            listOf(
                user("Both?"),
                ChatMessage(
                    Role.ASSISTANT,
                    "",
                    toolCalls = listOf(ToolCall("a", "first", "{}"), ToolCall("b", "second", "{}")),
                ),
                ChatMessage(Role.TOOL, "1", toolCallId = "a", toolName = "first"),
                ChatMessage(Role.TOOL, "2", toolCallId = "b", toolName = "second"),
            ),
            tools = listOf(ToolSpec("first", null, null), ToolSpec("second", null, null)),
        ).toConversationPlan()
        // Like LiteRT's own Conversation.handleToolCalls: one tool message with all responses of a parallel call.
        assertEquals(model("", LiteRtToolCallSpec("first", emptyMap()), LiteRtToolCallSpec("second", emptyMap())), plan.history.last())
        assertEquals(LastMessage.ToolResults(listOf(ClientToolResult("first", "1"), ClientToolResult("second", "2"))), plan.last)
        assertEquals(toolSpec("first" to 1L, "second" to 2L), plan.last.toMessageSpec())
    }

    @Test
    fun `parallel tool results in the history are grouped into one tool message`() {
        val plan = GenerationRequest(
            listOf(
                user("Berlin and Paris?"),
                ChatMessage(
                    Role.ASSISTANT,
                    "",
                    toolCalls = listOf(
                        ToolCall("a", "get_weather", """{"city":"Berlin"}"""),
                        ToolCall("b", "get_weather", """{"city":"Paris"}"""),
                    ),
                ),
                ChatMessage(Role.TOOL, "sunny", toolCallId = "a", toolName = "get_weather"),
                ChatMessage(Role.TOOL, """{"sky":"rain"}""", toolCallId = "b", toolName = "get_weather"),
                assistant("Berlin is sunny, Paris is rainy."),
                user("And Rome?"),
                ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("c", "get_weather", """{"city":"Rome"}"""))),
                ChatMessage(Role.TOOL, "hot", toolCallId = "c", toolName = "get_weather"),
                user("Thanks"),
            ),
            tools = listOf(weather),
        ).toConversationPlan()
        assertEquals(
            listOf(
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Berlin and Paris?"),
                model(
                    "",
                    LiteRtToolCallSpec("get_weather", mapOf("city" to "Berlin")),
                    LiteRtToolCallSpec("get_weather", mapOf("city" to "Paris")),
                ),
                toolSpec("get_weather" to "sunny", "get_weather" to mapOf("sky" to "rain")),
                model("Berlin is sunny, Paris is rainy."),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "And Rome?"),
                model("", LiteRtToolCallSpec("get_weather", mapOf("city" to "Rome"))),
                toolSpec("get_weather" to "hot"),
            ),
            plan.history,
        )
        assertEquals(LastMessage.User("Thanks"), plan.last)
    }

    @Test
    fun `fallback plan has no tools and a fresh seed`() {
        val plan = GenerationRequest(listOf(user("Hi")), tools = listOf(weather), toolChoice = ToolChoiceSpec.Required)
            .toConversationPlan { 7 }
        val fallback = plan.withoutTools(seed = 11)
        assertEquals(plan.copy(tools = emptyList(), toolChoice = null, sampler = plan.sampler.copy(seed = 11)), fallback)
    }

    @Test
    fun `tool result content is parsed as JSON when it is JSON`() {
        assertEquals(mapOf("a" to listOf(1L, "x")), toolResponseValue("""{"a":[1,"x"]}"""))
        assertEquals(listOf(true, false), toolResponseValue("[true,false]"))
        assertEquals(42L, toolResponseValue("42"))
        assertEquals(1.5, toolResponseValue("1.5"))
        assertEquals("quoted", toolResponseValue("\"quoted\""))
        assertEquals("sunny and warm", toolResponseValue("sunny and warm"))
        assertEquals("{broken", toolResponseValue("{broken"))
        assertEquals("", toolResponseValue(""))
        // JSON null has no useful value for the engine; the raw text is passed instead.
        assertEquals("null", toolResponseValue("null"))
        // Too large for Long and Double: kept exact.
        assertEquals(BigDecimal("1e400"), toolResponseValue("1e400"))
    }

    @Test
    fun `last message from a tool needs the tool name`() {
        assertFailsWith<IllegalArgumentException> {
            GenerationRequest(listOf(user("a"), ChatMessage(Role.TOOL, "x", toolCallId = "c"))).toConversationPlan()
        }
    }

    @Test
    fun `OpenAI tool schema becomes the OpenApiTool description`() {
        val description = Json.parseToJsonElement(weather.toToolDescriptionJson()).jsonObject
        assertEquals(setOf("name", "description", "parameters"), description.keys)
        assertEquals("get_weather", description["name"]!!.jsonPrimitive.content)
        assertEquals("Weather for a city", description["description"]!!.jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement(weather.parametersJson!!), description["parameters"])
    }

    @Test
    fun `tool without description and parameters gets empty defaults`() {
        val description = Json.parseToJsonElement(ToolSpec("now", null, null).toToolDescriptionJson()).jsonObject
        assertEquals("", description["description"]!!.jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement("""{"type":"object","properties":{}}"""), description["parameters"])
        // Names and descriptions with quotes and unicode stay valid JSON.
        val tricky = ToolSpec("x", "Say \"hi\" – 東京 \n ok", null).toToolDescriptionJson()
        assertEquals("Say \"hi\" – 東京 \n ok", Json.parseToJsonElement(tricky).jsonObject["description"]!!.jsonPrimitive.content)
    }

    @Test
    fun `tool call arguments map becomes a JSON string`() {
        class Lazy(private val text: String) : Number() {
            override fun toByte() = 0.toByte()
            override fun toDouble() = text.toDouble()
            override fun toFloat() = text.toFloat()
            override fun toInt() = 0
            override fun toLong() = 0L
            override fun toShort() = 0.toShort()
            override fun toString() = text
        }
        val arguments = linkedMapOf<String, Any?>(
            "city" to "München \"Altstadt\" 東京 😀\n",
            "count" to 3,
            "big" to 12345678901234L,
            "ratio" to 0.25,
            "lazy" to Lazy("17"),
            "weird" to Lazy("not-a-number"),
            "nan" to Double.NaN,
            "flag" to false,
            "nothing" to null,
            "list" to listOf(1, "two", listOf(3.5), mapOf("k" to null)),
            "array" to arrayOf<Any>("a", 1),
            "nested" to mapOf("a" to mapOf("b" to listOf(true))),
            "other" to 'c',
        )
        val json = argumentsToJson(arguments)
        val parsed = Json.parseToJsonElement(json).jsonObject
        assertEquals("München \"Altstadt\" 東京 😀\n", parsed["city"]!!.jsonPrimitive.content)
        assertEquals("3", parsed["count"].toString())
        assertEquals("12345678901234", parsed["big"].toString())
        assertEquals("0.25", parsed["ratio"].toString())
        assertEquals("17", parsed["lazy"].toString())
        assertEquals("\"not-a-number\"", parsed["weird"].toString())
        assertEquals("\"NaN\"", parsed["nan"].toString())
        assertEquals("false", parsed["flag"].toString())
        assertEquals("null", parsed["nothing"].toString())
        assertEquals("""[1,"two",[3.5],{"k":null}]""", parsed["list"].toString())
        assertEquals("""["a",1]""", parsed["array"].toString())
        assertEquals("""{"a":{"b":[true]}}""", parsed["nested"].toString())
        assertEquals("\"c\"", parsed["other"].toString())
        assertEquals("{}", argumentsToJson(emptyMap()))
    }

    @Test
    fun `engine tool call gets an id and JSON arguments`() {
        val call = LiteRtToolCallSpec("get_weather", mapOf("city" to "Berlin")).toToolCall(Random(1))
        assertTrue(call.id.matches(Regex("call_[A-Za-z0-9]{24}")), call.id)
        assertEquals("get_weather", call.name)
        assertEquals("""{"city":"Berlin"}""", call.argumentsJson)
    }

    @Test
    fun `tool rejection detection matches only the known LiteRT messages`() {
        // Messages from the 0.20.0 native library (strings in liblitertlm_jni.so).
        assertTrue(isToolRejectionMessage("INVALID_ARGUMENT: tool_choice other than \"auto\" requires LLGuidance tool call constraints. Build with ..."))
        assertTrue(isToolRejectionMessage("Constrained decoding is not supported for Lfm2DataProcessor."))
        assertTrue(isToolRejectionMessage("Failed to parse tool calls: unexpected token"))
        assertTrue(isToolRejectionMessage("Failed to parse JSON tool calls: x"))
        assertTrue(isToolRejectionMessage("Failed to parse Python tool calls: x"))
        assertTrue(isToolRejectionMessage("Failed to parse tool calls from code block: x"))
        assertTrue(isToolRejectionMessage("Tool calls must be an array."))
        assertFalse(isToolRejectionMessage(null))
        assertFalse(isToolRejectionMessage(""))
        assertFalse(isToolRejectionMessage("Input token ids are too long. Exceeding the maximum number of tokens"))
        assertFalse(isToolRejectionMessage("Failed to parse model file"))
        assertFalse(isToolRejectionMessage("tools must be an array."))
        assertFalse(isToolRejectionMessage("Tool name is required."))
    }

    @Test
    fun `images become hashes in the specs and bytes in the plan`() {
        val cat = ImageInput.of(byteArrayOf(1, 2, 3), "image/png")
        val dog = ImageInput.of(byteArrayOf(4, 5, 6), "image/jpeg")
        val plan = GenerationRequest(
            listOf(
                ChatMessage(Role.USER, "What is this?", images = listOf(cat)),
                assistant("A cat."),
                ChatMessage(Role.USER, "And this?", images = listOf(dog, cat)),
            ),
        ).toConversationPlan { 7 }
        assertEquals(
            listOf(
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "What is this?", imageHashes = listOf(cat.sha256)),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "A cat."),
            ),
            plan.history,
        )
        assertEquals(LastMessage.User("And this?", listOf(dog.sha256, cat.sha256)), plan.last)
        assertEquals(
            LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "And this?", imageHashes = listOf(dog.sha256, cat.sha256)),
            plan.last.toMessageSpec(),
        )
        // The bytes live in the plan only (one entry per distinct image), never in the specs a kept conversation stores.
        assertEquals(setOf(cat.sha256, dog.sha256), plan.images.keys)
        assertTrue(plan.images.getValue(cat.sha256).bytes.contentEquals(cat.bytes))
        // A request without images has none.
        assertTrue(GenerationRequest(listOf(user("Hi"))).toConversationPlan().images.isEmpty())
    }
}
