package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.Sampling
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.parseStrictJsonOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Runs only with `POCKETNODE_TEST_MODEL=/path/to/model.litertlm`. Checks the backend against the real engine on the CPU.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LiteRtRealModelTest {
    private val path: String? = System.getenv("POCKETNODE_TEST_MODEL")
    private lateinit var backend: LiteRtLmBackend
    private val logLines = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val recordingLog = ServerLog { level, message, error ->
        logLines += "$level $message"
        ServerLog.Stderr.log(level, message, error)
    }
    private var contextTokens = 0
    private var contextFixed = false

    /** Whether the loaded model reads images (vision backend started). */
    private var vision = false

    /** The backend's "Reuse conversation" switch. */
    @Volatile
    private var reuse = true

    /** The backend's "Context size" setting, read per load. */
    @Volatile
    private var contextSetting = DEFAULT_CONTEXT_TOKENS

    @BeforeAll
    fun loadModel() {
        assumeTrue(path != null && File(path).isFile, "POCKETNODE_TEST_MODEL not set")
        backend = LiteRtLmBackend(cacheDir = System.getProperty("java.io.tmpdir"), log = recordingLog, conversationReuse = { reuse }, contextTokens = { contextSetting })
        reload()
    }

    /** (Re)loads the model on the CPU; a new load also resets what the backend remembers about the session. */
    private fun reload() = runBlocking {
        val loaded = backend.load(ModelFile("test", path!!, File(path).length()), Accelerator.CPU, 4)
        assertEquals(Accelerator.CPU, loaded.accelerator)
        contextTokens = loaded.contextTokens
        contextFixed = loaded.contextFixed
        vision = loaded.vision
    }

    @AfterAll
    fun unload() {
        if (::backend.isInitialized) runBlocking { backend.unload() }
    }

    private fun ask(vararg messages: ChatMessage, maxTokens: Int? = 48, sampling: Sampling = Sampling()) =
        GenerationRequest(messages.toList(), maxTokens = maxTokens, sampling = sampling)

    private fun List<GenerationEvent>.text() =
        filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text }

    @Test
    fun `real model answers on CPU`() = runBlocking {
        val events = backend.generate(ask(ChatMessage(Role.USER, "Say hello in one short sentence."))).toList()
        println("Answer: ${events.text()}")
        assertTrue(events.text().isNotBlank())
        assertTrue(events.last() is GenerationEvent.Done)
        assertTrue(contextTokens > 0, "contextTokens = $contextTokens")
        // A dynamic model reports the size it was created with, not the file's default.
        if (!contextFixed) assertEquals(contextSetting, contextTokens)
    }

    @Test
    fun `real model respects maxTokens`() = runBlocking {
        val events = backend.generate(ask(ChatMessage(Role.USER, "Count from one to one hundred."), maxTokens = 5)).toList()
        val done = events.last() as GenerationEvent.Done
        println("Truncated: '${events.text()}' usage=${done.usage}")
        assertEquals(FinishReason.LENGTH, done.reason)
        assertTrue((done.usage?.completionTokens ?: 0) <= 5)
    }

    @Test
    fun `real model receives the system instruction`() = runBlocking {
        // A very small test model does not follow instructions reliably. So what is checked is that the
        // system instruction makes it into the prompt. Comparing against no system instruction does not work:
        // some chat templates then insert their own default instruction. Two instructions of
        // different length are compared.
        suspend fun promptTokens(system: String) = (
            backend.generate(
                ask(ChatMessage(Role.SYSTEM, system), ChatMessage(Role.USER, "Is the sky blue?"), maxTokens = 4),
            ).toList().last() as GenerationEvent.Done
            ).usage!!.promptTokens
        val short = promptTokens("Answer briefly.")
        val long = promptTokens("Answer briefly. " + "Be precise, friendly and calm in every reply. ".repeat(5))
        println("Prompt tokens short/long system instruction: $short/$long")
        assertTrue(long >= short + 30, "short=$short long=$long")
    }

    @Test
    fun `too long input fails with ContextLengthExceeded`() = runBlocking {
        // The smallest size, so that the prompt stays short; a model with a fixed size keeps its own.
        contextSetting = 4096
        try {
            reload()
            val error = assertFailsWith<EngineException.ContextLengthExceeded> {
                backend.generate(ask(ChatMessage(Role.USER, "word ".repeat(contextTokens + 200)))).toList()
            }
            assertEquals(contextTokens, error.limitTokens)
        } finally {
            contextSetting = DEFAULT_CONTEXT_TOKENS
            reload()
        }
    }

    @Test
    fun `real model uses the history`() = runBlocking {
        val events = backend.generate(
            ask(
                ChatMessage(Role.USER, "My name is Jan. Please remember it."),
                ChatMessage(Role.ASSISTANT, "Nice to meet you, Jan. I will remember your name."),
                ChatMessage(Role.USER, "What is my name? Answer with the name only."),
                maxTokens = 8,
                // Greedy, so that the test does not depend on chance.
                sampling = Sampling(topK = 1),
            ),
        ).toList()
        println("History: ${events.text()}")
        assertTrue("jan" in events.text().lowercase())
    }

    @Test
    fun `real model can be cancelled`() = runBlocking {
        val first = backend.generate(ask(ChatMessage(Role.USER, "Write a long story about a fox."), maxTokens = 400))
            .first { it is GenerationEvent.Token }
        assertTrue(first is GenerationEvent.Token)
        val next = backend.generate(ask(ChatMessage(Role.USER, "Say OK."), maxTokens = 8)).toList()
        assertTrue(next.last() is GenerationEvent.Done)
    }

    @Test
    fun `real model reports usage`() = runBlocking {
        val done = backend.generate(ask(ChatMessage(Role.USER, "Say OK."), maxTokens = 8)).toList().last() as GenerationEvent.Done
        println("Usage: ${done.usage}")
        val usage = done.usage
        assertTrue(usage != null && usage.promptTokens > 0 && usage.completionTokens > 0, "usage = $usage")
    }

    private val weatherTool = ToolSpec(
        "get_weather",
        "Returns the current weather for a city",
        """{"type":"object","properties":{"city":{"type":"string","description":"City name"}},"required":["city"]}""",
    )
    private val weatherQuestion = ChatMessage(Role.USER, "What is the weather in Berlin right now? Use the get_weather tool.")

    @Test
    fun `real model answers a tool request with tool calls or text`() = runBlocking {
        logLines.clear()
        val events = backend.generate(
            GenerationRequest(listOf(weatherQuestion), maxTokens = 128, tools = listOf(weatherTool)),
        ).toList()
        val calls = events.filterIsInstance<GenerationEvent.ToolCalls>().flatMap { it.calls }
        val done = events.last() as GenerationEvent.Done
        println("Tool request: text='${events.text()}' calls=$calls reason=${done.reason} warnings=${logLines.filter { it.startsWith("WARN") }}")
        if (calls.isNotEmpty()) {
            assertEquals(FinishReason.TOOL_CALLS, done.reason)
            calls.forEach { call ->
                assertTrue(call.id.matches(Regex("call_[A-Za-z0-9]{24}")), call.id)
                assertTrue(parseStrictJsonOrNull(call.argumentsJson) is JsonObject, call.argumentsJson)
            }
        } else {
            assertTrue(events.text().isNotBlank())
        }
    }

    @Test
    fun `real model continues after a tool result`() = runBlocking {
        val events = backend.generate(
            GenerationRequest(
                listOf(
                    weatherQuestion,
                    ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("call_1", "get_weather", """{"city":"Berlin"}"""))),
                    ChatMessage(
                        Role.TOOL,
                        """{"city":"Berlin","temperature_c":21,"sky":"sunny"}""",
                        toolCallId = "call_1",
                        toolName = "get_weather",
                    ),
                ),
                maxTokens = 64,
                tools = listOf(weatherTool),
            ),
        ).toList()
        println("After tool result: '${events.text()}' last=${events.last()}")
        assertTrue(events.last() is GenerationEvent.Done)
        assertTrue(events.text().isNotBlank() || events.any { it is GenerationEvent.ToolCalls })
    }

    @Test
    fun `real model handles parallel tool calls and grouped results`() = runBlocking {
        val question = ChatMessage(Role.USER, "What is the weather in Berlin and in Paris right now? Use the get_weather tool for each city.")
        val first = backend.generate(GenerationRequest(listOf(question), maxTokens = 200, tools = listOf(weatherTool))).toList()
        val calls = first.filterIsInstance<GenerationEvent.ToolCalls>().flatMap { it.calls }
        println("Parallel request: text='${first.text()}' calls=$calls")
        // Follow-up with two results, whether the model asked for both at once or not.
        val asked = calls.takeIf { it.size >= 2 }?.take(2) ?: listOf(
            ToolCall("call_a", "get_weather", """{"city":"Berlin"}"""),
            ToolCall("call_b", "get_weather", """{"city":"Paris"}"""),
        )
        val results = listOf("""{"temperature_c":21,"sky":"sunny"}""", """{"temperature_c":12,"sky":"rain"}""")
        val followUp = backend.generate(
            GenerationRequest(
                listOf(question, ChatMessage(Role.ASSISTANT, "", toolCalls = asked)) +
                    asked.zip(results) { call, result -> ChatMessage(Role.TOOL, result, toolCallId = call.id, toolName = call.name) },
                maxTokens = 96,
                tools = listOf(weatherTool),
            ),
        ).toList()
        println("Parallel follow-up: '${followUp.text()}' last=${followUp.last()}")
        assertTrue(followUp.last() is GenerationEvent.Done)
        assertTrue(followUp.text().isNotBlank() || followUp.any { it is GenerationEvent.ToolCalls })
    }

    @Test
    fun `real model with required tool choice does not fail`() = runBlocking {
        logLines.clear()
        val events = backend.generate(
            GenerationRequest(listOf(weatherQuestion), maxTokens = 200, tools = listOf(weatherTool), toolChoice = ToolChoiceSpec.Required),
        ).toList()
        println("Required: text='${events.text()}' last=${events.last()} warnings=${logLines.filter { it.startsWith("WARN") }}")
        assertTrue(events.last() is GenerationEvent.Done)
        assertTrue(events.text().isNotBlank() || events.any { it is GenerationEvent.ToolCalls })
        assertTrue(logLines.count { it.startsWith("WARN") } <= 1)
    }

    @Test
    fun `real model with tool choice none answers as text`() = runBlocking {
        val events = backend.generate(
            GenerationRequest(listOf(weatherQuestion), maxTokens = 64, tools = listOf(weatherTool), toolChoice = ToolChoiceSpec.None),
        ).toList()
        println("None: '${events.text()}' last=${events.last()}")
        assertTrue(events.none { it is GenerationEvent.ToolCalls })
        assertTrue(events.text().isNotBlank())
    }

    @Test
    fun `a side request between two turns leaves the chat reusable`() = runBlocking {
        reload()
        val first = ChatMessage(Role.USER, "My name is Alice. Reply with one short sentence.")
        val answer = backend.generate(ask(first)).toList().text()
        val title = backend.generate(ask(ChatMessage(Role.USER, "### Task:\nWrite a title of at most four words for this chat: $answer"), maxTokens = 30)).toList()
        assertTrue(title.text().isNotBlank())
        logLines.clear()
        val second = backend.generate(ask(first, ChatMessage(Role.ASSISTANT, answer), ChatMessage(Role.USER, "What is my name?"))).toList()
        println("Title: ${title.text()} / second turn: ${second.text()}")
        assertTrue((second.last() as GenerationEvent.Done).usage!!.reusedTokens > 0, logLines.toString())
        assertTrue("Alice" in second.text(), second.text())
    }

    @Test
    fun `Qwen3_5 makes structured calls and answers from the result`() = runBlocking {
        assumeTrue(isQwen35(path!!), "only for Qwen3.5")
        val weather = ToolSpec(
            "get_weather", "Current weather for a city",
            """{"type":"object","properties":{"city":{"type":"string"},"days":{"type":"integer"}},"required":["city"]}""",
        )
        val question = ChatMessage(Role.USER, "What is the weather in Hamburg right now?")
        val request = ask(question, maxTokens = 120, sampling = Sampling(topK = 1)).copy(tools = listOf(weather))
        val events = backend.generate(request).toList()
        val call = events.filterIsInstance<GenerationEvent.ToolCalls>().single().calls.single()
        println("Call: ${call.name} ${call.argumentsJson}, text before it: '${events.text()}'")
        assertEquals("get_weather", call.name)
        assertTrue("Hamburg" in call.argumentsJson)
        assertFalse("<tool_call>" in events.text())
        val next = request.copy(
            messages = listOf(
                question,
                ChatMessage(Role.ASSISTANT, events.text(), toolCalls = listOf(call)),
                ChatMessage(Role.TOOL, """{"temperature_c":7,"sky":"rain"}""", toolCallId = call.id, toolName = call.name),
            ),
        )
        val answer = backend.generate(next).toList()
        println("Answer from the result: ${answer.text()}")
        assertTrue("7" in answer.text(), answer.text())
        assertTrue((answer.last() as GenerationEvent.Done).usage!!.reusedTokens > 0)
    }

    @Test
    fun `corrupt model file fails to load`() = runBlocking<Unit> {
        val broken = File.createTempFile("broken", ".litertlm").apply { writeText("not a model") }
        val empty = File.createTempFile("empty", ".litertlm")
        val other = LiteRtLmBackend(log = ServerLog { _, _, _ -> })
        for (file in listOf(broken, empty)) {
            assertFailsWith<IllegalStateException> { other.load(ModelFile("broken", file.path, file.length()), Accelerator.CPU, 2) }
        }
        broken.delete()
        empty.delete()
    }

    @Test
    fun `answers vary without sampling values`() = runBlocking {
        val prompt = ChatMessage(Role.USER, "Invent a name for a cat. Answer with the name only.")
        val answers = List(4) { backend.generate(ask(prompt, maxTokens = 12)).toList().text() }
        println("Answers without sampling values: $answers")
        assertTrue(answers.toSet().size > 1, "always the same answer: $answers")
    }

    @Test
    fun `two-turn chat reuses the conversation and answers from turn 1`() = runBlocking {
        // granite-350m (1280 tokens) needs 1024 free entries for any prefill, so its history stays short.
        val filler = "The weather report for the region lists mild temperatures, light wind and occasional clouds. ".repeat(if (contextTokens >= 4096) 40 else 8)
        val first = ChatMessage(
            Role.USER,
            "Here is some background text. $filler\nImportant: my cat is called Miso. Reply with the single word OK.",
        )
        // Greedy and with room for the short reply, so that turn 1 ends naturally and is kept.
        fun turn(vararg messages: ChatMessage) = ask(*messages, maxTokens = 64, sampling = Sampling(topK = 1))
        logLines.clear()
        val turn1 = backend.generate(turn(first)).toList()
        val done1 = turn1.last() as GenerationEvent.Done
        println("Turn 1: '${turn1.text()}' $done1")
        assertEquals(FinishReason.STOP, done1.reason)
        val second = turn(first, ChatMessage(Role.ASSISTANT, turn1.text()), ChatMessage(Role.USER, "What is my cat called? Answer with the name only."))

        val reusedStart = System.nanoTime()
        val reused = backend.generate(second).toList()
        val reusedMs = (System.nanoTime() - reusedStart) / 1_000_000
        val reusedLine = logLines.single { "Conversation reused" in it }
        val keptTokens = Regex("reused: (\\d+) history").find(reusedLine)!!.groupValues[1].toInt()
        val reusedUsage = (reused.last() as GenerationEvent.Done).usage!!

        reuse = false
        val freshStart = System.nanoTime()
        val fresh = try {
            backend.generate(second).toList()
        } finally {
            reuse = true
        }
        val freshMs = (System.nanoTime() - freshStart) / 1_000_000
        val freshUsage = (fresh.last() as GenerationEvent.Done).usage!!
        println(
            "Turn 2 reused: '${reused.text()}' $reusedUsage in $reusedMs ms (kept $keptTokens tokens); " +
                "fresh: '${fresh.text()}' $freshUsage in $freshMs ms; turn 1 usage ${done1.usage}",
        )
        assertTrue("miso" in reused.text().lowercase(), reused.text())
        // The kept conversation grew by turn 1 instead of starting over.
        val usage1 = done1.usage!!
        assertTrue(keptTokens >= usage1.promptTokens + usage1.completionTokens - 2, "kept $keptTokens, turn 1 $usage1")
        assertTrue(reusedUsage.promptTokens > keptTokens, "reused $reusedUsage, kept $keptTokens")
        // prompt_tokens means the full prompt either way.
        assertTrue(kotlin.math.abs(reusedUsage.promptTokens - freshUsage.promptTokens) <= 8, "reused $reusedUsage, fresh $freshUsage")
    }

    @Test
    fun `a history too long to continue still gets a correct answer`() = runBlocking {
        // Leaves fewer free KV entries than a prefill work group needs on small-context models (granite-350m:
        // 1280 tokens, prefill group 1024), so the engine refuses to continue and the backend falls back.
        val filler = "The weather report for the region lists mild temperatures, light wind and occasional clouds. ".repeat(40)
        val first = ChatMessage(Role.USER, "Background: $filler\nImportant: my dog is called Pixel. Reply with the single word OK.")
        fun turn(vararg messages: ChatMessage) = ask(*messages, maxTokens = 32, sampling = Sampling(topK = 1))
        val turn1 = backend.generate(turn(first)).toList()
        assertEquals(FinishReason.STOP, (turn1.last() as GenerationEvent.Done).reason)
        logLines.clear()
        val turn2 = backend.generate(
            turn(first, ChatMessage(Role.ASSISTANT, turn1.text()), ChatMessage(Role.USER, "What is my dog called? Answer with the name only.")),
        ).toList()
        println("Long history: '${turn2.text()}' ${turn2.last()} log=${logLines.filter { "onversation" in it }}")
        assertTrue("pixel" in turn2.text().lowercase(), turn2.text())
        assertTrue(logLines.none { it.startsWith("ERROR") })
        if (logLines.any { "reuse refused by the engine" in it }) {
            // After a refusal the session keeps nothing: the next turn starts fresh at once, without a second refusal.
            logLines.clear()
            val turn3 = backend.generate(
                turn(
                    first, ChatMessage(Role.ASSISTANT, turn1.text()), ChatMessage(Role.USER, "What is my dog called? Answer with the name only."),
                    ChatMessage(Role.ASSISTANT, turn2.text()), ChatMessage(Role.USER, "Repeat the name once more."),
                ),
            ).toList()
            println("Turn after refusal: '${turn3.text()}' log=${logLines.filter { "onversation" in it }}")
            assertTrue("pixel" in turn3.text().lowercase(), turn3.text())
            assertEquals(listOf("INFO Conversation started fresh (reuse not supported by this model)"), logLines.filter { "onversation" in it })
            // The refusal holds until the next load; the other tests expect a session that still keeps conversations.
            reload()
        }
    }

    @Test
    fun `tool result continues the conversation that made the call`() = runBlocking {
        // Identical settings in both turns (tools, tool choice, sampler, max tokens), as an agent client sends them.
        fun turn(messages: List<ChatMessage>) =
            GenerationRequest(messages, maxTokens = 128, sampling = Sampling(topK = 1), tools = listOf(weatherTool))
        logLines.clear()
        val turn1 = backend.generate(turn(listOf(weatherQuestion))).toList()
        val calls = turn1.filterIsInstance<GenerationEvent.ToolCalls>().flatMap { it.calls }
        println("Tool turn 1: text='${turn1.text()}' calls=$calls ${turn1.last()}")
        assumeTrue(calls.isNotEmpty(), "the model answered without a tool call; the continuation cannot be checked")
        // The client echoes the calls (with our ids) and answers each with an unusual value.
        val second = turn(
            listOf(weatherQuestion, ChatMessage(Role.ASSISTANT, turn1.text(), toolCalls = calls)) +
                calls.map {
                    ChatMessage(Role.TOOL, """{"city":"Berlin","temperature_c":17,"sky":"foggy"}""", toolCallId = it.id, toolName = it.name)
                },
        )

        logLines.clear()
        val reusedStart = System.nanoTime()
        val reused = backend.generate(second).toList()
        val reusedMs = (System.nanoTime() - reusedStart) / 1_000_000
        val reuseLog = logLines.filter { "onversation" in it }
        val reusedUsage = (reused.last() as GenerationEvent.Done).usage

        reuse = false
        val freshStart = System.nanoTime()
        val fresh = try {
            backend.generate(second).toList()
        } finally {
            reuse = true
        }
        val freshMs = (System.nanoTime() - freshStart) / 1_000_000
        val freshUsage = (fresh.last() as GenerationEvent.Done).usage
        println(
            "Tool turn 2 reused: '${reused.text()}' $reusedUsage in $reusedMs ms log=$reuseLog; " +
                "fresh: '${fresh.text()}' $freshUsage in $freshMs ms",
        )
        assertEquals(1, reuseLog.size, reuseLog.toString())
        assertTrue(reuseLog.single().startsWith("INFO Conversation reused"), reuseLog.toString())
        fun usesTheResult(text: String) = "17" in text || "fog" in text.lowercase()
        assertTrue(usesTheResult(reused.text()), reused.text())
        assertTrue(usesTheResult(fresh.text()), fresh.text())
        assertTrue(kotlin.math.abs(reusedUsage!!.promptTokens - freshUsage!!.promptTokens) <= 8, "reused $reusedUsage, fresh $freshUsage")
    }

    /** A screenshot-like PNG: dark text on white, drawn here so no binary test file is needed (AWT exists on the desktop JVM). */
    private fun screenshot(text: String): ByteArray {
        val image = java.awt.image.BufferedImage(900, 260, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = java.awt.Color.WHITE
        g.fillRect(0, 0, image.width, image.height)
        g.color = java.awt.Color(30, 30, 30)
        g.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 34)
        g.drawString("Invoice", 40, 80)
        g.font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 34)
        g.drawString(text, 40, 160)
        g.dispose()
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun `reads the text of a generated screenshot`() = runBlocking {
        val png = ImageInput.of(screenshot("Invoice number: RE-2026-04711"), "image/png")
        val question = ChatMessage(Role.USER, "What is the invoice number in this image? Answer with the number only.", images = listOf(png))
        fun turn(vararg messages: ChatMessage) = ask(*messages, maxTokens = 32, sampling = Sampling(topK = 1))
        if (!vision) {
            // A text model refuses images instead of answering as if they were not there.
            val error = assertFailsWith<EngineException.ImagesNotSupported> { backend.generate(turn(question)).toList() }
            println("Text model and an image: ${error.message}")
            return@runBlocking
        }
        logLines.clear()
        val start = System.nanoTime()
        val first = backend.generate(turn(question)).toList()
        val firstMs = (System.nanoTime() - start) / 1_000_000
        val done = first.last() as GenerationEvent.Done
        println("Screenshot: '${first.text()}' ${done.usage} in $firstMs ms")
        assertTrue("RE-2026-04711" in first.text(), first.text())
        assertEquals(FinishReason.STOP, done.reason)

        // The text follow-up resends the image with the history (as Open WebUI and the web chat do) and is reused.
        logLines.clear()
        val followStart = System.nanoTime()
        val follow = backend.generate(
            turn(question, ChatMessage(Role.ASSISTANT, first.text()), ChatMessage(Role.USER, "Which year is part of that number? Answer with the year only.")),
        ).toList()
        val followMs = (System.nanoTime() - followStart) / 1_000_000
        val followUsage = (follow.last() as GenerationEvent.Done).usage
        println("Follow-up: '${follow.text()}' $followUsage in $followMs ms log=${logLines.filter { "onversation" in it }}")
        assertTrue(logLines.any { it.startsWith("INFO Conversation reused") }, logLines.toString())
        assertTrue("2026" in follow.text(), follow.text())
        assertTrue((followUsage?.reusedTokens ?: 0) > 200, "the image's tokens were not read again: $followUsage")
    }

    @Test
    fun `an image in the history of a new conversation is read`() = runBlocking {
        assumeTrue(vision, "the model has no vision")
        val png = ImageInput.of(screenshot("Invoice number: RE-2026-04711"), "image/png")
        val question = ChatMessage(Role.USER, "What is the invoice number in this image? Answer with the number only.", images = listOf(png))
        fun turn(vararg messages: ChatMessage) = ask(*messages, maxTokens = 32, sampling = Sampling(topK = 1))
        val first = backend.generate(turn(question)).toList()
        // Without reuse the follow-up opens a new conversation: the image goes in with the replayed history.
        reuse = false
        logLines.clear()
        val start = System.nanoTime()
        val follow = try {
            backend.generate(
                turn(question, ChatMessage(Role.ASSISTANT, first.text()), ChatMessage(Role.USER, "Which year is part of that number? Answer with the year only.")),
            ).toList()
        } finally {
            reuse = true
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        val usage = (follow.last() as GenerationEvent.Done).usage
        println("Image in a new conversation's history: '${follow.text()}' $usage in $ms ms log=${logLines.filter { "onversation" in it }}")
        assertTrue(logLines.any { "Conversation started fresh (reuse switched off)" in it }, logLines.toString())
        assertTrue("2026" in follow.text(), follow.text())
        // The image's tokens were read again with the history.
        assertTrue((usage?.promptTokens ?: 0) > 250 && usage?.reusedTokens == 0, "$usage")
    }

    @Test
    fun `a damaged image is unsupported_image`() = runBlocking {
        assumeTrue(vision, "the model has no vision")
        // Valid PNG magic bytes (so the API layer lets it through), then cut off: only the engine's decoder notices.
        val damaged = ImageInput.of(screenshot("broken").copyOf(120), "image/png")
        logLines.clear()
        val error = assertFailsWith<EngineException.ImageUnreadable> {
            backend.generate(ask(ChatMessage(Role.USER, "What is this?", images = listOf(damaged)))).toList()
        }
        println("Damaged image: ${error.message}; engine: ${generateSequence<Throwable>(error) { it.cause }.last().message}")
        assertFalse(logLines.any { it.startsWith("ERROR") }, logLines.toString())
        // The model keeps working afterwards.
        assertTrue(backend.generate(ask(ChatMessage(Role.USER, "Say OK."), maxTokens = 8)).toList().last() is GenerationEvent.Done)
    }
}

/**
 * Runs only when `/tmp/models/Qwen2.5_Coder_3B_It.litertlm` exists: a model whose own chat template LiteRT-LM 0.20.0
 * cannot apply (it concatenates `message.content`, which the Kotlin API always passes as a list of parts). The backend
 * must answer through the ChatML fallback. A class of its own so that only one engine is loaded at a time.
 */
class LiteRtTemplateFallbackRealModelTest {
    private val path = "/tmp/models/Qwen2.5_Coder_3B_It.litertlm"

    @Test
    fun `a model whose template the engine cannot apply answers through the ChatML fallback`() = runBlocking<Unit> {
        assumeTrue(File(path).isFile, "$path not present")
        val logLines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val log = ServerLog { level, message, error ->
            logLines += "$level $message"
            ServerLog.Stderr.log(level, message, error)
        }
        val backend = LiteRtLmBackend(cacheDir = System.getProperty("java.io.tmpdir"), log = log)
        try {
            backend.load(ModelFile("qwen", path, File(path).length()), Accelerator.CPU, 4)
            val events = backend.generate(
                GenerationRequest(
                    listOf(
                        ChatMessage(Role.SYSTEM, "You are a helpful assistant. Answer briefly."),
                        ChatMessage(Role.USER, "My name is Jan. Please remember it."),
                        ChatMessage(Role.ASSISTANT, "Nice to meet you, Jan. I will remember your name."),
                        ChatMessage(Role.USER, "What is my name? Answer with the name only."),
                    ),
                    maxTokens = 8,
                    sampling = Sampling(topK = 1),
                ),
            ).toList()
            val text = events.filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text }
            println("Fallback answer: $text")
            assertTrue(events.last() is GenerationEvent.Done)
            assertTrue(text.isNotBlank())
            assertTrue("Jan" in text, text)
            assertTrue(logLines.any { it.startsWith("WARN") && "ChatML" in it }, logLines.toString())
        } finally {
            backend.unload()
        }
    }
}
