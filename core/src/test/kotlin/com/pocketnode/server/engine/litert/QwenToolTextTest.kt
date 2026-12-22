package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QwenToolTextTest {
    private val weather = ToolSpec("get_weather", "Weather", """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""")
    private val search = ToolSpec(
        "search",
        null,
        """{"type":"object","properties":{"query":{"type":"string"},"count":{"type":"integer"},"fresh":{"type":"boolean"},
           "tags":{"type":"array"},"filter":{"type":"object"},"limit":{"anyOf":[{"type":"number"},{"type":"null"}]}}}""",
    )

    private fun plan(
        system: String? = "Be brief.",
        tools: List<ToolSpec> = listOf(weather),
        choice: ToolChoiceSpec? = ToolChoiceSpec.Auto,
        history: List<LiteRtMessageSpec> = emptyList(),
    ) = ConversationPlan(system, history, LastMessage.User("Hi"), SamplerValues(1, 1.0, 1.0, 1), null, tools, choice)

    private fun call(name: String, vararg parameters: Pair<String, String>) =
        "<tool_call>\n<function=$name>\n" + parameters.joinToString("") { (k, v) -> "<parameter=$k>\n$v\n</parameter>\n" } + "</function>\n</tool_call>"

    /** Feeds [answer] in pieces of [size] characters; returns the whole text and the result. */
    private fun parse(answer: String, size: Int = answer.length, tools: List<ToolSpec> = listOf(weather, search)): Pair<String, QwenToolParser.Result> {
        val parser = QwenToolParser(tools)
        val text = answer.chunked(size).joinToString("") { parser.feed(it) }
        val result = parser.finish()
        return text + result.text to result
    }

    @Test
    fun `recognises Qwen3_5 files by name`() {
        assertTrue(isQwen35("/models/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm"))
        assertTrue(isQwen35("/models/qwen3.5-0.8b.litertlm"))
        assertFalse(isQwen35("/Qwen3.5/gemma-4-E2B-it.litertlm"))
        assertFalse(isQwen35("/models/Qwen3-4B.litertlm"))
    }

    @Test
    fun `the system message is what Qwen's own template writes`() {
        val expected = checkNotNull(javaClass.getResourceAsStream("/qwen35-tool-system.txt")).use { it.readBytes().decodeToString() }
        val changed = plan().withToolText()
        assertEquals(expected, changed.systemInstruction)
        assertEquals(emptyList(), changed.tools)
        assertNull(changed.toolChoice)
    }

    @Test
    fun `a forced call is asked for in words`() {
        assertTrue("You MUST reply with a function call." in plan(choice = ToolChoiceSpec.Required).withToolText().systemInstruction!!)
        assertTrue("the function get_weather." in plan(choice = ToolChoiceSpec.Function("get_weather")).withToolText().systemInstruction!!)
    }

    @Test
    fun `history calls and results become text also without offered tools`() {
        val history = listOf(
            LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "Weather?"),
            LiteRtMessageSpec(
                LiteRtMessageSpec.Kind.MODEL,
                "Let me look.",
                toolCalls = listOf(LiteRtToolCallSpec("get_weather", mapOf("city" to "Bonn")), LiteRtToolCallSpec("search", mapOf("count" to 3L, "tags" to listOf("a", "b")))),
            ),
            LiteRtMessageSpec(LiteRtMessageSpec.Kind.TOOL, "", toolResponses = listOf(LiteRtToolResponseSpec("get_weather", "7 °C"), LiteRtToolResponseSpec("search", mapOf("n" to 1L)))),
        )
        val source = plan(system = null, tools = emptyList(), choice = null, history = history)
        assertTrue(source.usesTools())
        val changed = source.withToolText()
        assertNull(changed.systemInstruction)
        assertEquals(
            listOf(
                history[0],
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Let me look.\n\n${call("get_weather", "city" to "Bonn")}\n${call("search", "count" to "3", "tags" to """["a", "b"]""")}"),
                LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "<tool_response>\n7 °C\n</tool_response>\n<tool_response>\n{\"n\": 1}\n</tool_response>"),
            ),
            changed.history,
        )
        assertFalse(plan(tools = emptyList(), choice = null).usesTools())
    }

    @Test
    fun `values are typed by the schema`() {
        val answer = call("search", "query" to "42", "count" to "3", "fresh" to "True", "tags" to """["a"]""", "filter" to """{"x":1}""", "limit" to "null", "other" to "5")
        val (text, result) = parse(answer)
        assertEquals("", text)
        assertEquals("""{"query":"42","count":3,"fresh":true,"tags":["a"],"filter":{"x":1},"limit":null,"other":"5"}""", result.calls.single().argumentsJson)
        // What does not fit its type stays text.
        assertEquals("""{"count":"many"}""", parse(call("search", "count" to "many")).second.calls.single().argumentsJson)
    }

    @Test
    fun `text and parallel calls arrive the same in pieces of any size`() {
        val answer = "I will check < both.\n\n${call("get_weather", "city" to "Bonn")}\n${call("get_weather", "city" to "Köln\nDeutz")}\n"
        for (size in 1..answer.length) {
            val (text, result) = parse(answer, size)
            assertEquals("I will check < both.", text, "pieces of $size")
            assertEquals(listOf("""{"city":"Bonn"}""", """{"city":"Köln\nDeutz"}"""), result.calls.map { it.argumentsJson })
            assertEquals(2, result.calls.map { it.id }.toSet().size)
            assertFalse(result.malformed)
        }
    }

    @Test
    fun `plain text passes unchanged and is only held back where a call may start`() {
        val parser = QwenToolParser(listOf(weather))
        assertEquals("a", parser.feed("a "))
        assertEquals(" b", parser.feed("b\n<tool"))
        assertEquals("\n<tools> c", parser.feed("s> c\n"))
        val rest = parser.finish()
        assertEquals("\n", rest.text)
        assertEquals(emptyList(), rest.calls)
    }

    @Test
    fun `unusable calls stay text`() {
        val answers = listOf(
            "Look:\n${call("delete_all")}\nDone",
            "<tool_call>\n{\"name\":\"get_weather\"}\n</tool_call>",
            "<tool_call>\n<function=get_weather>\nstray\n</function>\n</tool_call>",
            // Cut off by the token limit.
            "Hm.\n<tool_call>\n<function=get_weather>\n<parameter=city>\nBo",
        )
        for (answer in answers) for (size in listOf(1, 7, answer.length)) {
            val (text, result) = parse(answer, size)
            assertEquals(answer, text)
            assertEquals(emptyList(), result.calls)
            assertTrue(result.malformed)
        }
    }

    @Test
    fun `a call without the closing tag counts when its function is complete`() {
        val (text, result) = parse(call("get_weather", "city" to "Bonn").removeSuffix("\n</tool_call>"), 5)
        assertEquals("", text)
        assertEquals("""{"city":"Bonn"}""", result.calls.single().argumentsJson)
    }

    @Test
    fun `a value may contain the closing parameter tag`() {
        assertEquals("""{"query":"a </parameter> b"}""", parse(call("search", "query" to "a </parameter> b")).second.calls.single().argumentsJson)
    }
}
