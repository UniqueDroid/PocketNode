package com.pocketnode.server.engine

import com.pocketnode.server.engine.GenerationEvent.Done
import com.pocketnode.server.engine.GenerationEvent.Token
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakeBackendTest {
    private val m1 = ModelFile("m1", "/models/m1.litertlm", 100)
    private val request = GenerationRequest(listOf(ChatMessage(Role.USER, "eins zwei drei")))

    @Test
    fun `emits configured tokens then Done STOP`() = runTest {
        val events = FakeBackend(tokens = listOf("A", "B")).generate(request).toList()
        assertEquals(
            listOf(Token("A"), Token("B"), Done(FinishReason.STOP, Usage(promptTokens = 3, completionTokens = 2))),
            events,
        )
    }

    @Test
    fun `load records calls and reports accelerator`() = runTest {
        val backend = FakeBackend()
        assertEquals(LoadedModel("m1", Accelerator.GPU, 4096), backend.load(m1, Accelerator.GPU, 4))
        assertEquals(Accelerator.CPU, backend.load(m1, Accelerator.NPU, 4).accelerator)
        assertEquals(listOf("m1", "m1"), backend.loadCalls)
    }

    @Test
    fun `load throws for ids in failLoadFor`() = runTest {
        val backend = FakeBackend(failLoadFor = setOf("m1"))
        assertFailsWith<IllegalStateException> { backend.load(m1, Accelerator.GPU, 4) }
    }

    @Test
    fun `throws after failAfterTokens`() = runTest {
        val backend = FakeBackend(tokens = listOf("A", "B", "C"), failAfterTokens = 1)
        val seen = mutableListOf<GenerationEvent>()
        assertFailsWith<IllegalStateException> { backend.generate(request).collect { seen += it } }
        assertEquals(listOf<GenerationEvent>(Token("A")), seen)
        assertEquals(0, backend.activeGenerations)
    }

    @Test
    fun `activeGenerations returns to zero after cancel`() = runTest {
        val backend = FakeBackend(tokenDelayMs = 50)
        assertEquals(Token("Hello"), backend.generate(request).first())
        assertEquals(0, backend.activeGenerations)
    }

    private val weatherTool = ToolSpec("get_weather", null, null)

    @Test
    fun `use tool phrase with tools emits a tool call`() = runTest {
        val req = GenerationRequest(listOf(ChatMessage(Role.USER, "please use tool get_weather now")), tools = listOf(weatherTool))
        val events = FakeBackend().generate(req).toList()
        val calls = events.filterIsInstance<GenerationEvent.ToolCalls>().single().calls.single()
        assertEquals("get_weather", calls.name)
        assertEquals("{}", calls.argumentsJson)
        assertTrue(Regex("call_[A-Za-z0-9]{24}").matches(calls.id))
        assertEquals(FinishReason.TOOL_CALLS, (events.last() as Done).reason)
        assertTrue(events.none { it is Token })
    }

    @Test
    fun `use tool phrase without tools or with choice none answers normally`() = runTest {
        val plain = GenerationRequest(listOf(ChatMessage(Role.USER, "use tool get_weather")))
        assertTrue(FakeBackend().generate(plain).toList().none { it is GenerationEvent.ToolCalls })
        val none = plain.copy(tools = listOf(weatherTool), toolChoice = ToolChoiceSpec.None)
        assertTrue(FakeBackend().generate(none).toList().none { it is GenerationEvent.ToolCalls })
    }

    @Test
    fun `tool result message is answered with the result`() = runTest {
        val req = GenerationRequest(
            listOf(
                ChatMessage(Role.USER, "use tool get_weather"),
                ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("call_1", "get_weather", "{}"))),
                ChatMessage(Role.TOOL, "sunny", toolCallId = "call_1", toolName = "get_weather"),
            ),
            tools = listOf(weatherTool),
        )
        val events = FakeBackend().generate(req).toList()
        assertEquals("Tool result: sunny", events.filterIsInstance<Token>().joinToString("") { it.text })
        assertEquals(FinishReason.STOP, (events.last() as Done).reason)
    }

    @Test
    fun `newToolCallId has the OpenAI shape`() {
        assertTrue(Regex("call_[A-Za-z0-9]{24}").matches(newToolCallId()))
        assertTrue(newToolCallId() != newToolCallId())
    }
}
