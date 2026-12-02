package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiteRtMappingTest {
    private fun user(text: String) = ChatMessage(Role.USER, text)
    private fun system(text: String) = ChatMessage(Role.SYSTEM, text)
    private fun assistant(text: String) = ChatMessage(Role.ASSISTANT, text)

    @Test
    fun `single user message`() {
        val plan = GenerationRequest(listOf(user("Hi"))).toConversationPlan { 7 }
        assertEquals(ConversationPlan(null, emptyList(), "Hi", SamplerValues(40, 0.95, 1.0, 7), null), plan)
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
        assertEquals(listOf(user("one"), assistant("two"), user("three"), assistant("four")), plan.history)
        assertEquals("five", plan.lastUserText)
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
}
