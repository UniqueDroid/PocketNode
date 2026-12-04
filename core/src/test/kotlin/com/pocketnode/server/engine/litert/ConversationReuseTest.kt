package com.pocketnode.server.engine.litert

import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConversationReuseTest {
    private fun user(text: String) = LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, text)
    private fun model(text: String, vararg calls: LiteRtToolCallSpec) =
        LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, text, toolCalls = calls.toList())
    private fun results(vararg results: ClientToolResult) = LastMessage.ToolResults(results.toList())

    private val weather = ToolSpec("get_weather", "Weather", """{"type":"object"}""")

    private fun plan(
        history: List<LiteRtMessageSpec>,
        last: LastMessage = LastMessage.User("And now?"),
        system: String? = "Be brief.",
        tools: List<ToolSpec> = emptyList(),
        sampler: SamplerValues = SamplerValues(40, 0.95, 1.0, seed = 11),
        maxOutputTokens: Int? = 256,
    ) = ConversationPlan(system, history, last, sampler, maxOutputTokens, tools, if (tools.isEmpty()) null else ToolChoiceSpec.Auto)

    /** What the backend keeps after the first turn: history + sent message + reply. */
    private fun kept(first: ConversationPlan, reply: LiteRtMessageSpec) =
        KeptContent(first.reuseKey(), first.history + first.last.toMessageSpec() + reply)

    private val firstTurn = plan(emptyList(), LastMessage.User("Hi"))
    private val keptHi = kept(firstTurn, model("Hello!"))

    @Test
    fun `identical history and new user message reuses`() {
        val next = plan(listOf(user("Hi"), model("Hello!")))
        assertEquals(ReuseDecision.Reuse(LastMessage.User("And now?")), decideReuse(keptHi, next, enabled = true))
    }

    @Test
    fun `trimmed whitespace still reuses`() {
        val next = plan(listOf(user("  Hi\n"), model("\nHello! ")))
        assertTrue(decideReuse(keptHi, next, enabled = true) is ReuseDecision.Reuse)
    }

    @Test
    fun `changed assistant text is fresh`() {
        val next = plan(listOf(user("Hi"), model("Hello")))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, next, enabled = true))
        val changedUser = plan(listOf(user("Hey"), model("Hello!")))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, changedUser, enabled = true))
        val roleSwapped = plan(listOf(model("Hi"), model("Hello!")))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, roleSwapped, enabled = true))
    }

    @Test
    fun `tool calls match by name and arguments, ids ignored`() {
        val first = plan(emptyList(), LastMessage.User("Weather?"), tools = listOf(weather))
        // The engine's argument map, in the engine's key order.
        val reply = model("", LiteRtToolCallSpec("get_weather", linkedMapOf("city" to "Berlin", "days" to 2L, "opts" to mapOf("b" to true, "a" to null))))
        val kept = kept(first, reply)
        // The client echoes the call (our id, its own key order); the API layer turns it into a spec again.
        val echoed = ToolCall("call_any", "get_weather", """{"opts":{"a":null,"b":true},"days":2,"city":"Berlin"}""").toToolCallSpec()
        val result = results(ClientToolResult("get_weather", """{"t":21}"""))
        val same = plan(listOf(user("Weather?"), model("", echoed)), result, tools = listOf(weather))
        assertEquals(ReuseDecision.Reuse(result), decideReuse(kept, same, enabled = true))

        val otherArgs = ToolCall("call_any", "get_weather", """{"city":"Paris","days":2,"opts":{"a":null,"b":true}}""").toToolCallSpec()
        val different = plan(listOf(user("Weather?"), model("", otherArgs)), result, tools = listOf(weather))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, different, enabled = true))
        val otherName = plan(listOf(user("Weather?"), model("", echoed.copy(name = "get_time"))), result, tools = listOf(weather))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, otherName, enabled = true))
        val noCall = plan(listOf(user("Weather?"), model("")), result, tools = listOf(weather))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, noCall, enabled = true))
    }

    @Test
    fun `tool result group as new message reuses`() {
        val call = LiteRtToolCallSpec("get_weather", mapOf("city" to "Berlin"))
        val first = plan(listOf(user("Weather?"), model("", call)), results(ClientToolResult("get_weather", """{"t":21}""")), tools = listOf(weather))
        val kept = kept(first, model("It is 21 degrees."))
        // History with the earlier result group (name + value), then a second group as the new message.
        val again = results(ClientToolResult("get_weather", "sunny"), ClientToolResult("get_weather", "rain"))
        val historyWithResult = first.history + LastMessage.ToolResults(listOf(ClientToolResult("get_weather", """{ "t": 21 }"""))).toMessageSpec() +
            model("It is 21 degrees.", call)
        // The kept reply had no call, so this history differs.
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, plan(historyWithResult, again, tools = listOf(weather)), true))

        val matching = first.history + LastMessage.ToolResults(listOf(ClientToolResult("get_weather", """{ "t": 21 }"""))).toMessageSpec() +
            model("It is 21 degrees.")
        assertEquals(ReuseDecision.Reuse(again), decideReuse(kept, plan(matching, again, tools = listOf(weather)), true))

        val otherValue = first.history + LastMessage.ToolResults(listOf(ClientToolResult("get_weather", """{"t":22}"""))).toMessageSpec() +
            model("It is 21 degrees.")
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, plan(otherValue, again, tools = listOf(weather)), true))
        val otherName = first.history + LastMessage.ToolResults(listOf(ClientToolResult("get_time", """{"t":21}"""))).toMessageSpec() +
            model("It is 21 degrees.")
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(kept, plan(otherName, again, tools = listOf(weather)), true))
    }

    @Test
    fun `different system prompt, tools, sampler or explicit seed is fresh`() {
        val history = listOf(user("Hi"), model("Hello!"))
        val settings = ReuseDecision.Fresh(FreshReason.SETTINGS_DIFFER)
        assertEquals(settings, decideReuse(keptHi, plan(history, system = "Be long."), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, system = null), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, tools = listOf(weather)), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, sampler = SamplerValues(1, 0.95, 1.0, 11)), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, sampler = SamplerValues(40, 0.5, 1.0, 11)), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, sampler = SamplerValues(40, 0.95, 0.2, 11)), true))
        assertEquals(settings, decideReuse(keptHi, plan(history, maxOutputTokens = 512), true))

        val seeded = plan(emptyList(), LastMessage.User("Hi"), sampler = SamplerValues(40, 0.95, 1.0, 5, seedRequested = true))
        val keptSeeded = kept(seeded, model("Hello!"))
        val sameSeed = plan(history, sampler = SamplerValues(40, 0.95, 1.0, 5, seedRequested = true))
        assertTrue(decideReuse(keptSeeded, sameSeed, true) is ReuseDecision.Reuse)
        assertEquals(settings, decideReuse(keptSeeded, plan(history, sampler = SamplerValues(40, 0.95, 1.0, 6, seedRequested = true)), true))
        assertEquals(settings, decideReuse(keptSeeded, plan(history, sampler = SamplerValues(40, 0.95, 1.0, 5)), true))
    }

    @Test
    fun `random seed is not part of the key`() {
        val next = plan(listOf(user("Hi"), model("Hello!")), sampler = SamplerValues(40, 0.95, 1.0, seed = 987654))
        assertTrue(decideReuse(keptHi, next, enabled = true) is ReuseDecision.Reuse)
    }

    @Test
    fun `two new messages is fresh`() {
        val next = plan(listOf(user("Hi"), model("Hello!"), user("Something else")))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, next, enabled = true))
        // A shorter history (the client dropped a turn) is fresh too.
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, plan(listOf(user("Hi"))), true))
        assertEquals(ReuseDecision.Fresh(FreshReason.HISTORY_DIFFERS), decideReuse(keptHi, plan(emptyList()), true))
    }

    @Test
    fun `switch off is fresh`() {
        val next = plan(listOf(user("Hi"), model("Hello!")))
        assertEquals(ReuseDecision.Fresh(FreshReason.DISABLED), decideReuse(keptHi, next, enabled = false))
    }

    @Test
    fun `nothing kept is fresh`() {
        assertEquals(ReuseDecision.Fresh(FreshReason.FIRST_REQUEST), decideReuse(null, firstTurn, enabled = true))
    }

    @Test
    fun `canonical arguments sort keys at every level`() {
        assertEquals(
            canonicalArguments(mapOf("b" to listOf(mapOf("y" to 1L, "x" to 2L)), "a" to "s")),
            canonicalArguments(linkedMapOf("a" to "s", "b" to listOf(linkedMapOf("x" to 2L, "y" to 1L)))),
        )
        assertEquals("""{"a":"s","b":[{"x":2,"y":1}]}""", canonicalArguments(mapOf("b" to listOf(mapOf("y" to 1L, "x" to 2L)), "a" to "s")))
    }

    @Test
    fun `new message estimate is generous`() {
        assertTrue(estimateTokens(LastMessage.User("x".repeat(300))) >= 100)
        assertTrue(estimateTokens(results(ClientToolResult("get_weather", "y".repeat(300)))) >= 100)
        assertTrue(estimateTokens(LastMessage.User("")) > 0)
        // Characters become tokens first; the template overhead is added per message and per result, in tokens.
        assertEquals(100 + 16, estimateTokens(LastMessage.User("x".repeat(300))))
        assertEquals((100 + 16) + (50 + 16) + 16, estimateTokens(results(ClientToolResult("get_weather", "y".repeat(289)), ClientToolResult("abc", "z".repeat(147)))))
    }
}
