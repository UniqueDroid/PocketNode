package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationEvent.Done
import com.pocketnode.server.engine.GenerationEvent.Token
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.Usage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Test runtime: records calls and can throw on open per accelerator. */
private class FakeRuntime(
    val failOn: Set<Accelerator> = emptySet(),
    val chunks: List<String> = listOf("Hal", "lo"),
    val usage: Pair<Int, Int>? = 7 to 2,
    val endless: Boolean = false,
    /** Returned after the text chunks when the plan offers tools. */
    val toolCalls: List<ToolCall> = emptyList(),
    /** How many generations with tools throw [ToolsRejectedException]. */
    val rejectTools: Int = 0,
    /** Whether the rejection comes after the text chunks (true) or before any output (false). */
    val rejectAfterText: Boolean = false,
    /** Return [toolCalls] even when the plan offers no tools (an engine/model that calls anyway). */
    val callsWithoutTools: Boolean = false,
) : LiteRtRuntime {
    val opened = CopyOnWriteArrayList<Pair<String, Accelerator>>()
    val npuDirs = CopyOnWriteArrayList<String?>()
    val sessions = CopyOnWriteArrayList<FakeSession>()
    val logs = CopyOnWriteArrayList<ServerLog>()

    override fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String?,
        log: ServerLog,
    ): LiteRtSession {
        opened += modelPath to accelerator
        logs += log
        npuDirs += npuLibraryDir
        if (accelerator in failOn) throw IllegalStateException("$accelerator intentionally broken")
        return FakeSession(this).also { sessions += it }
    }
}

private class FakeSession(private val runtime: FakeRuntime) : LiteRtSession {
    var closed = false
    var cancelled = 0
    val plans = CopyOnWriteArrayList<ConversationPlan>()
    override val contextTokens = 1280

    var rejected = 0

    override fun generate(plan: ConversationPlan, onDone: (Int?, Int?) -> Unit): Flow<SessionOutput> = flow {
        plans += plan
        val reject = plan.tools.isNotEmpty() && rejected < runtime.rejectTools
        if (reject && !runtime.rejectAfterText) {
            rejected++
            throw ToolsRejectedException("Failed to parse tool calls: boom", IllegalStateException("native"))
        }
        try {
            runtime.chunks.forEach { emit(SessionOutput.Text(it)) }
            if (reject) {
                // Calls the engine returned before failing still come through.
                if (runtime.toolCalls.isNotEmpty()) emit(SessionOutput.ToolCalls(runtime.toolCalls))
                rejected++
                throw ToolsRejectedException("Failed to parse tool calls: late", IllegalStateException("native late"))
            }
            if ((plan.tools.isNotEmpty() || runtime.callsWithoutTools) && runtime.toolCalls.isNotEmpty()) {
                emit(SessionOutput.ToolCalls(runtime.toolCalls))
            }
            if (runtime.endless) awaitCancellation()
            onDone(runtime.usage?.first, runtime.usage?.second)
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled++
            throw e
        }
    }

    override fun close() {
        closed = true
    }
}

class LiteRtLmBackendTest {
    private val model = ModelFile("gemma", "/models/gemma.litertlm", 1)
    private val request = GenerationRequest(listOf(ChatMessage(Role.USER, "Hi")))
    private val logs = CopyOnWriteArrayList<Pair<ServerLog.Level, String>>()
    private val log = ServerLog { level, message, _ -> logs += level to message }

    private fun backend(runtime: FakeRuntime, dispatcher: kotlinx.coroutines.CoroutineDispatcher) =
        LiteRtLmBackend(runtime = runtime, log = log, dispatcher = dispatcher)

    @Test
    fun `loads on GPU when it works`() = runTest {
        val runtime = FakeRuntime()
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 1280), loaded)
        assertEquals(listOf("/models/gemma.litertlm" to Accelerator.GPU), runtime.opened.toList())
    }

    @Test
    fun `falls back to CPU when GPU fails and logs a warning`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU))
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(Accelerator.CPU, loaded.accelerator)
        assertEquals(listOf(Accelerator.GPU, Accelerator.CPU), runtime.opened.map { it.second })
        assertEquals(1, logs.count { it.first == ServerLog.Level.WARN })
        assertTrue("GPU" in logs.single { it.first == ServerLog.Level.WARN }.second)
    }

    @Test
    fun `NPU preference starts with GPU`() = runTest {
        val runtime = FakeRuntime()
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.NPU, 4)
        assertEquals(Accelerator.GPU, loaded.accelerator)
    }

    @Test
    fun `throws when CPU fails too`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU, Accelerator.CPU))
        val error = assertFailsWith<IllegalStateException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        }
        assertTrue("CPU" in error.message.orEmpty())
    }

    @Test
    fun `strict load tries only the preferred accelerator`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU))
        assertFailsWith<IllegalStateException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, strict = true)
        }
        assertEquals(listOf(Accelerator.GPU), runtime.opened.map { it.second })
    }

    @Test
    fun `fallback chain failure throws a typed non-strict BackendLoadException ending in the root cause`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU, Accelerator.CPU))
        val error = assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        }
        assertEquals(model.id, error.modelId)
        assertEquals(Accelerator.CPU, error.accelerator)
        assertEquals(false, error.strict)
        assertEquals("Model '${model.id}' could not be loaded on the CPU either", error.message)
        assertEquals("CPU intentionally broken", error.cause?.message)
    }

    @Test
    fun `strict failure throws a typed strict BackendLoadException with the preferred accelerator`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU))
        val error = assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, strict = true)
        }
        assertEquals(Accelerator.GPU, error.accelerator)
        assertEquals(true, error.strict)
        assertEquals("Model '${model.id}' could not be loaded on GPU", error.message)
        assertEquals("GPU intentionally broken", error.cause?.message)
    }

    @Test
    fun `CPU-only load that fails is reported as strict because nothing else was tried`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.CPU))
        val error = assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4)
        }
        assertEquals(Accelerator.CPU, error.accelerator)
        assertEquals(true, error.strict)
        assertEquals("Model '${model.id}' could not be loaded on CPU", error.message)
    }

    @Test
    fun `strict NPU load does not start with GPU`() = runTest {
        val runtime = FakeRuntime()
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.NPU, 4, strict = true)
        assertEquals(Accelerator.NPU, loaded.accelerator)
        assertEquals(listOf(Accelerator.NPU), runtime.opened.map { it.second })
    }

    @Test
    fun `NPU is supported only with a library dir`() {
        assertFalse(Accelerator.NPU in LiteRtLmBackend(runtime = FakeRuntime()).supported)
        assertTrue(Accelerator.NPU in LiteRtLmBackend(runtime = FakeRuntime(), npuLibraryDir = "/npu").supported)
    }

    @Test
    fun `NPU load passes the library dir`() = runTest {
        val runtime = FakeRuntime()
        val backend = LiteRtLmBackend(runtime = runtime, npuLibraryDir = "/npu", log = log, dispatcher = StandardTestDispatcher(testScheduler))
        val loaded = backend.load(model, Accelerator.NPU, 4)
        assertEquals(Accelerator.NPU, loaded.accelerator)
        assertEquals(listOf<String?>("/npu"), runtime.npuDirs.toList())
    }

    @Test
    fun `NPU falls back to GPU then CPU`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.NPU, Accelerator.GPU))
        val backend = LiteRtLmBackend(runtime = runtime, npuLibraryDir = "/npu", log = log, dispatcher = StandardTestDispatcher(testScheduler))
        val loaded = backend.load(model, Accelerator.NPU, 4)
        assertEquals(Accelerator.CPU, loaded.accelerator)
        assertEquals(listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU), runtime.opened.map { it.second })
        assertEquals(2, logs.count { it.first == ServerLog.Level.WARN })
    }

    @Test
    fun `CPU preference never tries GPU`() = runTest {
        val runtime = FakeRuntime()
        backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4)
        assertEquals(listOf(Accelerator.CPU), runtime.opened.map { it.second })
    }

    @Test
    fun `load closes the previous session`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.load(model.copy(id = "zwei"), Accelerator.GPU, 4)
        assertEquals(listOf(true, false), runtime.sessions.map { it.closed })
        backend.unload()
        assertEquals(listOf(true, true), runtime.sessions.map { it.closed })
    }

    @Test
    fun `generate emits tokens then Done with usage`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val events = backend.generate(request).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        assertEquals(LastMessage.User("Hi"), runtime.sessions.single().plans.single().last)
    }

    @Test
    fun `generate without usage yields Done with null usage`() = runTest {
        val runtime = FakeRuntime(usage = null)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        assertEquals(Done(FinishReason.STOP, null), backend.generate(request).toList().last())
    }

    @Test
    fun `reaching maxTokens reports LENGTH`() = runTest {
        val runtime = FakeRuntime(usage = 7 to 2)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val last = backend.generate(request.copy(maxTokens = 2)).toList().last()
        assertEquals(Done(FinishReason.LENGTH, Usage(7, 2)), last)
    }

    @Test
    fun `cancelling the flow cancels the session`() = runTest {
        val runtime = FakeRuntime(endless = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        assertEquals(Token("Hal"), backend.generate(request).first())
        assertEquals(1, runtime.sessions.single().cancelled)
    }

    @Test
    fun `generate before load throws`() = runTest {
        val backend = backend(FakeRuntime(), StandardTestDispatcher(testScheduler))
        assertFailsWith<IllegalStateException> { backend.generate(request).toList() }
    }

    @Test
    fun `last message from assistant is rejected by the backend too`() = runTest {
        val backend = backend(FakeRuntime(), StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val bad = GenerationRequest(listOf(ChatMessage(Role.USER, "Hi"), ChatMessage(Role.ASSISTANT, "Hello")))
        assertFailsWith<IllegalArgumentException> { backend.generate(bad).toList<GenerationEvent>() }
    }

    // --- Tool calling ---

    private val toolRequest = request.copy(tools = listOf(ToolSpec("get_weather", null, null)))
    private val call = ToolCall("call_abc", "get_weather", """{"city":"Berlin"}""")

    @Test
    fun `tool calls are emitted before Done with TOOL_CALLS`() = runTest {
        val runtime = FakeRuntime(chunks = emptyList(), toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val events = backend.generate(toolRequest).toList()
        assertEquals(listOf(GenerationEvent.ToolCalls(listOf(call)), Done(FinishReason.TOOL_CALLS, Usage(7, 2))), events)
        val plan = runtime.sessions.single().plans.single()
        assertEquals(toolRequest.tools, plan.tools)
        assertEquals(ToolChoiceSpec.Auto, plan.toolChoice)
    }

    @Test
    fun `text before tool calls is kept`() = runTest {
        val runtime = FakeRuntime(toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val events = backend.generate(toolRequest).toList()
        assertEquals(
            listOf(Token("Hal"), Token("lo"), GenerationEvent.ToolCalls(listOf(call)), Done(FinishReason.TOOL_CALLS, Usage(7, 2))),
            events,
        )
    }

    @Test
    fun `tool choice none offers no tools and answers as text`() = runTest {
        val runtime = FakeRuntime(toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val events = backend.generate(toolRequest.copy(toolChoice = ToolChoiceSpec.None)).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        assertEquals(emptyList(), runtime.sessions.single().plans.single().tools)
    }

    @Test
    fun `request without tools sends no tools and no tool choice`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(request.copy(toolChoice = ToolChoiceSpec.Required)).toList()
        val plan = runtime.sessions.single().plans.single()
        assertEquals(emptyList(), plan.tools)
        assertEquals(null, plan.toolChoice)
    }

    @Test
    fun `engine rejecting tools retries once without tools and warns`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(toolRequest.copy(toolChoice = ToolChoiceSpec.Required)).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val plans = runtime.sessions.single().plans
        assertEquals(2, plans.size)
        assertEquals(toolRequest.tools, plans[0].tools)
        assertEquals(emptyList(), plans[1].tools)
        assertEquals(null, plans[1].toolChoice)
        assertEquals(plans[0].last, plans[1].last)
        assertEquals(plans[0].history, plans[1].history)
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("'gemma'" in warning, warning)
        assertTrue("Failed to parse tool calls: boom" in warning, warning)
        assertEquals(1, logs.count { it.first == ServerLog.Level.WARN })
    }

    @Test
    fun `tool rejection after text was streamed ends with the text and warns`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1, rejectAfterText = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(toolRequest.copy(maxTokens = 1)).toList()
        // No retry (the text already went out) and no error: the answer ends with what was streamed.
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, null)), events)
        assertEquals(1, runtime.sessions.single().plans.size)
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("'gemma'" in warning, warning)
        assertTrue("Failed to parse tool calls: late" in warning, warning)
    }

    @Test
    fun `tool calls before a late engine failure are still returned`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1, rejectAfterText = true, toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(toolRequest).toList()
        assertEquals(
            listOf(Token("Hal"), Token("lo"), GenerationEvent.ToolCalls(listOf(call)), Done(FinishReason.TOOL_CALLS, null)),
            events,
        )
        assertEquals(1, logs.count { it.first == ServerLog.Level.WARN })
    }

    @Test
    fun `retry without tools uses a fresh seed`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(toolRequest).toList()
        val plans = runtime.sessions.single().plans
        assertEquals(2, plans.size)
        assertTrue(plans[0].sampler.seed != plans[1].sampler.seed, "seeds: ${plans.map { it.sampler.seed }}")
        assertEquals(plans[0].sampler.copy(seed = plans[1].sampler.seed), plans[1].sampler)
    }

    @Test
    fun `tool calls without offered tools are dropped with a warning`() = runTest {
        val runtime = FakeRuntime(toolCalls = listOf(call, call.copy(id = "call_def")), callsWithoutTools = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(toolRequest.copy(toolChoice = ToolChoiceSpec.None)).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("'gemma'" in warning && "2 tool call" in warning, warning)
    }

    @Test
    fun `history tool call arguments that are not an object are logged`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val history = listOf(
            ChatMessage(Role.USER, "Hi"),
            ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("c", "get_weather", "[1]"))),
            ChatMessage(Role.TOOL, "x", toolCallId = "c", toolName = "get_weather"),
        )
        backend.generate(toolRequest.copy(messages = history)).toList()
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("get_weather" in warning, warning)
    }

    @Test
    fun `backend passes its log to the runtime`() = runTest {
        val runtime = FakeRuntime()
        backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertTrue(runtime.logs.single() === log)
    }
}
