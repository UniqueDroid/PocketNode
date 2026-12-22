package com.pocketnode.server.engine.litert

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.api.toApiError
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.ChatMessage
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.FinishReason
import com.pocketnode.server.engine.GenerationEvent
import com.pocketnode.server.engine.GenerationEvent.Done
import com.pocketnode.server.engine.GenerationEvent.Token
import com.pocketnode.server.engine.GenerationRequest
import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.LoadedModel
import com.pocketnode.server.engine.ModelCapabilities
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.engine.Role
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import com.pocketnode.server.engine.Usage
import com.pocketnode.server.engine.withLimits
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
    /** Prefill and decode tokens every send reports. */
    val usage: Pair<Int, Int>? = 7 to 2,
    @Volatile var endless: Boolean = false,
    /** Returned after the text chunks when the plan offers tools. */
    val toolCalls: List<ToolCall> = emptyList(),
    /** How many generations with tools throw [ToolsRejectedException]. */
    val rejectTools: Int = 0,
    /** Whether the rejection comes after the text chunks (true) or before any output (false). */
    val rejectAfterText: Boolean = false,
    /** Return [toolCalls] even when the plan offers no tools (an engine/model that calls anyway). */
    val callsWithoutTools: Boolean = false,
    /** Thrown by a send after the text chunks. */
    @Volatile var failSend: Throwable? = null,
    /** Thrown before any output by a send to a conversation that already holds a turn (the engine refusing reuse). */
    @Volatile var failContinuedSend: Throwable? = null,
    /** Thrown by every send before any output (e.g. an engine error about images). */
    @Volatile var failBeforeOutput: Throwable? = null,
    /** Sends to conversations whose plan matches throw [TemplateRejectedException] before any output. */
    @Volatile var rejectTemplate: (ConversationPlan) -> Boolean = { false },
    /** Every reply carries channel content (reasoning) before its text, like a template that thinks by default. */
    @Volatile var channelContent: Boolean = false,
    /** Loads with any engine option fail (a stale profile, an option the model no longer supports). */
    val failWithOptions: Boolean = false,
    /** What the model file says about vision; `null` makes reading it fail. */
    val vision: Boolean? = false,
    /** Opening with the vision backend fails (e.g. its delegate cannot start); text-only works. */
    val failVisionInit: Boolean = false,
    /** What the model file says about a dynamic context. */
    val dynamicContext: Boolean = false,
    /** Opening throws when this says so for the accelerator and the requested context. */
    val failContext: (Accelerator, Int?) -> Boolean = { _, _ -> false },
    /** What the model's chat template does with tools. */
    val templateShowsTools: Boolean = true,
    /** Opening a conversation throws while another one is open (not enough memory). */
    val oneConversation: Boolean = false,
    /** Sends throw before any output while another conversation is open (memory allocated at the first send). */
    val sendsAlone: Boolean = false,
    /** Opening with the vision backend throws when this says so for the requested context (text-only is not affected). */
    val failVisionContext: (Int?) -> Boolean = { false },
) : LiteRtRuntime {
    val opened = CopyOnWriteArrayList<Pair<String, Accelerator>>()

    /** The requested context (`maxTokens`) of every open, in order. */
    val openedContext = CopyOnWriteArrayList<Int?>()

    override fun isDynamicContext(modelPath: String): Boolean = dynamicContext

    /** The vision flag of every open, in order. */
    val openedVision = CopyOnWriteArrayList<Boolean>()

    /** Paths whose capabilities were read, in order. */
    val visionReads = CopyOnWriteArrayList<String>()

    override fun hasVision(modelPath: String): Boolean {
        visionReads += modelPath
        return vision ?: throw IllegalStateException("cannot read model info")
    }
    val npuDirs = CopyOnWriteArrayList<String?>()
    val openedOptions = CopyOnWriteArrayList<EngineOptions>()
    val sessions = CopyOnWriteArrayList<FakeSession>()
    val logs = CopyOnWriteArrayList<ServerLog>()

    /** Opens and closes of sessions and conversations, in order. */
    val events = CopyOnWriteArrayList<String>()

    override fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String?,
        log: ServerLog,
        options: EngineOptions,
        vision: Boolean,
    ): LiteRtSession {
        opened += modelPath to accelerator
        openedContext += maxTokens
        openedVision += vision
        openedOptions += options
        logs += log
        npuDirs += npuLibraryDir
        if (accelerator in failOn) throw IllegalStateException("$accelerator intentionally broken")
        if (failWithOptions && options.any) throw IllegalStateException("options not supported")
        if (failVisionInit && vision) throw IllegalStateException("vision delegate failed")
        if (failContext(accelerator, maxTokens)) throw IllegalStateException("$accelerator cannot allocate $maxTokens tokens")
        if (vision && failVisionContext(maxTokens)) throw IllegalStateException("vision backend cannot allocate $maxTokens tokens")
        return FakeSession(this, sessions.size, maxTokens).also { sessions += it }
    }
}

/** [maxTokens]: the requested context; without one the session has the model file's 1280. */
private class FakeSession(val runtime: FakeRuntime, val number: Int, maxTokens: Int? = null) : LiteRtSession {
    var closed = false

    /** The plans of all conversations opened in this session, in order. */
    val plans = CopyOnWriteArrayList<ConversationPlan>()
    val conversations = CopyOnWriteArrayList<FakeConversation>()
    override val contextTokens = maxTokens ?: 1280
    override val contextFixed = maxTokens == null

    var rejected = 0

    /** Cancellations over all conversations. */
    val cancelled get() = conversations.sumOf { it.cancelled }

    /** Conversations not closed yet. */
    val alive get() = conversations.filter { !it.closed }

    var toolChecks = 0

    override fun rendersTools(): Boolean = runtime.templateShowsTools.also { toolChecks++ }

    override fun openConversation(plan: ConversationPlan): LiteRtConversation {
        check(!closed) { "session closed" }
        if (runtime.oneConversation && alive.isNotEmpty()) throw IllegalStateException("no memory for a second KV cache")
        plans += plan
        runtime.events += "open conversation ${conversations.size}"
        return FakeConversation(this, plan, conversations.size).also { conversations += it }
    }

    override fun close() {
        closed = true
        runtime.events += "close session $number"
    }
}

/** A multi-turn conversation: every send appends to it, like LiteRT-LM's KV cache. */
private class FakeConversation(val session: FakeSession, val plan: ConversationPlan, val number: Int) : LiteRtConversation {
    private val runtime = session.runtime
    var closed = false
    var cancelled = 0

    /** Every message sent to this conversation, in order. */
    val sent = CopyOnWriteArrayList<LiteRtMessageSpec>()

    /** The tool choice of every send, in order. */
    val toolChoices = CopyOnWriteArrayList<ToolChoiceSpec?>()

    /** The image bytes every send could look up, in order. */
    val sentImages = CopyOnWriteArrayList<Map<String, ImageInput>>()
    var tokens = 0

    override fun tokenCount(): Int = tokens

    override fun send(
        message: LiteRtMessageSpec,
        toolChoice: ToolChoiceSpec?,
        images: Map<String, ImageInput>,
        onDone: (Int?, Int?) -> Unit,
    ): Flow<SessionOutput> = flow {
        check(!closed) { "conversation closed" }
        // Like the real translation: a message whose image bytes are missing cannot be sent.
        message.imageHashes.forEach { check(it in images) { "image $it missing" } }
        sent += message
        sentImages += images
        toolChoices += toolChoice
        if (sent.size > 1) runtime.failContinuedSend?.let { throw it }
        runtime.failBeforeOutput?.let { throw it }
        if (runtime.sendsAlone && session.alive.size > 1) throw IllegalStateException("no memory for a second KV cache")
        if (runtime.rejectTemplate(plan)) {
            throw TemplateRejectedException("Failed to apply template: string and sequence", IllegalStateException("native template"))
        }
        val reject = plan.tools.isNotEmpty() && session.rejected < runtime.rejectTools
        if (reject && !runtime.rejectAfterText) {
            session.rejected++
            throw ToolsRejectedException("Failed to parse tool calls: boom", IllegalStateException("native"))
        }
        try {
            if (runtime.channelContent) emit(SessionOutput.ChannelContent)
            runtime.chunks.forEach { emit(SessionOutput.Text(it)) }
            if (reject) {
                // Calls the engine returned before failing still come through.
                if (runtime.toolCalls.isNotEmpty()) emit(SessionOutput.ToolCalls(runtime.toolCalls))
                session.rejected++
                throw ToolsRejectedException("Failed to parse tool calls: late", IllegalStateException("native late"))
            }
            runtime.failSend?.let { throw it }
            if ((plan.tools.isNotEmpty() || runtime.callsWithoutTools) && runtime.toolCalls.isNotEmpty()) {
                emit(SessionOutput.ToolCalls(runtime.toolCalls))
            }
            if (runtime.endless) awaitCancellation()
            tokens += (runtime.usage?.first ?: 0) + (runtime.usage?.second ?: 0)
            onDone(runtime.usage?.first, runtime.usage?.second)
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled++
            throw e
        }
    }

    override fun close() {
        check(!closed) { "conversation $number closed twice" }
        closed = true
        runtime.events += "close conversation $number"
    }
}

class LiteRtLmBackendTest {
    private val model = ModelFile("gemma", "/models/gemma.litertlm", 1)
    private val request = GenerationRequest(listOf(ChatMessage(Role.USER, "Hi")))
    private val logs = CopyOnWriteArrayList<Pair<ServerLog.Level, String>>()
    private val logErrors = CopyOnWriteArrayList<Throwable>()
    private val log = ServerLog { level, message, error ->
        logs += level to message
        if (error != null) logErrors += error
    }

    private fun backend(
        runtime: FakeRuntime,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        reuse: () -> Boolean = { true },
        context: () -> Int = { DEFAULT_CONTEXT_TOKENS },
    ) = LiteRtLmBackend(runtime = runtime, log = log, dispatcher = dispatcher, conversationReuse = reuse, contextTokens = context)

    @Test
    fun `loads on GPU when it works`() = runTest {
        val runtime = FakeRuntime()
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 1280, contextFixed = true), loaded)
        assertEquals(listOf("/models/gemma.litertlm" to Accelerator.GPU), runtime.opened.toList())
    }

    @Test
    fun `dynamic model gets the context setting`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true)
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler), context = { 65536 }).load(model, Accelerator.GPU, 4)
        assertEquals(listOf<Int?>(65536), runtime.openedContext.toList())
        assertEquals(65536, loaded.contextTokens)
        assertFalse(loaded.contextFixed)
    }

    @Test
    fun `fixed model gets no context and keeps its own`() = runTest {
        val runtime = FakeRuntime(dynamicContext = false)
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler), context = { 65536 }).load(model, Accelerator.GPU, 4)
        assertEquals(listOf<Int?>(null), runtime.openedContext.toList())
        assertEquals(1280, loaded.contextTokens)
        assertTrue(loaded.contextFixed)
    }

    @Test
    fun `the context setting is read per load`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true)
        var setting = 8192
        val backend = backend(runtime, StandardTestDispatcher(testScheduler), context = { setting })
        backend.load(model, Accelerator.CPU, 4)
        setting = 32768
        backend.load(model, Accelerator.CPU, 4)
        assertEquals(listOf<Int?>(8192, 32768), runtime.openedContext.toList())
    }

    @Test
    fun `steps down on the same accelerator before the next tier`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true, failContext = { acc, tokens -> acc == Accelerator.GPU && (tokens ?: 0) > 4096 })
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(listOf(Accelerator.GPU, Accelerator.GPU, Accelerator.GPU), runtime.opened.map { it.second })
        assertEquals(listOf<Int?>(16384, 8192, 4096), runtime.openedContext.toList())
        assertEquals(Accelerator.GPU, loaded.accelerator)
        assertEquals(4096, loaded.contextTokens)
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }.map { it.second }
        assertEquals(
            listOf(
                "Model 'gemma' did not start on GPU with a context of 16384 tokens; trying 8192",
                "Model 'gemma' did not start on GPU with a context of 8192 tokens; trying 4096",
            ),
            warnings,
        )
        assertTrue(warnings.all { "context" in it })
        // Only the successful session is left; the failed opens never returned one.
        assertEquals(1, runtime.sessions.size)
    }

    @Test
    fun `falls to the next tier when even the smallest context fails`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true, failOn = setOf(Accelerator.GPU))
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(
            listOf(Accelerator.GPU to 16384, Accelerator.GPU to 8192, Accelerator.GPU to 4096, Accelerator.CPU to 16384),
            runtime.opened.map { it.second }.zip(runtime.openedContext.map { it!! }),
        )
        assertEquals(Accelerator.CPU, loaded.accelerator)
        assertEquals(16384, loaded.contextTokens)
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }.map { it.second }
        assertEquals(2, warnings.count { "context" in it }, warnings.toString())
        assertTrue(warnings.last().startsWith("GPU not usable"), warnings.toString())
    }

    @Test
    fun `strict load does not step down the context`() = runTest {
        // Measurements compare candidates at the configured context, never at a smaller one.
        val runtime = FakeRuntime(dynamicContext = true, failContext = { acc, tokens -> acc == Accelerator.GPU && (tokens ?: 0) > 4096 })
        assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, strict = true)
        }
        assertEquals(listOf(Accelerator.GPU to 16384), runtime.opened.map { it.second }.zip(runtime.openedContext.map { it!! }))
        assertTrue(logs.none { "context" in it.second }, logs.toString())
    }

    @Test
    fun `the loaded line names the context in use`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true, failContext = { _, tokens -> (tokens ?: 0) > 8192 })
        backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4)
        assertEquals("Model 'gemma' loaded on CPU with a context of 8192 tokens", logs.last { it.first == ServerLog.Level.INFO }.second)
    }

    @Test
    fun `a vision model steps down with the vision backend before going text-only`() = runTest {
        val runtime = FakeRuntime(vision = true, dynamicContext = true, failVisionContext = { (it ?: 0) > 4096 })
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 4096, vision = true), loaded)
        assertEquals(listOf<Int?>(16384, 8192, 4096), runtime.openedContext.toList())
        assertEquals(listOf(true, true, true), runtime.openedVision.toList())
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }.map { it.second }
        assertEquals(
            listOf(
                "Model 'gemma' did not start on GPU with image support and a context of 16384 tokens; trying 8192",
                "Model 'gemma' did not start on GPU with image support and a context of 8192 tokens; trying 4096",
            ),
            warnings,
        )
    }

    @Test
    fun `a vision model goes text-only only after vision failed at the smallest context`() = runTest {
        val runtime = FakeRuntime(vision = true, dynamicContext = true, failVisionContext = { true })
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 16384, vision = false), loaded)
        assertEquals(
            listOf<Pair<Int?, Boolean>>(16384 to true, 8192 to true, 4096 to true, 16384 to false),
            runtime.openedContext.zip(runtime.openedVision),
        )
        assertTrue(logs.last { it.first == ServerLog.Level.WARN }.second.endsWith("loaded without image support"), logs.toString())
    }

    @Test
    fun `a fixed model is tried once per accelerator`() = runTest {
        val runtime = FakeRuntime(dynamicContext = false, failOn = setOf(Accelerator.GPU))
        backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(listOf(Accelerator.GPU to null, Accelerator.CPU to null), runtime.opened.map { it.second }.zip(runtime.openedContext))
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
    fun `load passes the engine options to every tier it tries`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.GPU))
        val options = EngineOptions(speculativeDecoding = true)
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, options = options)
        assertEquals(Accelerator.CPU, loaded.accelerator)
        assertEquals(listOf(options, options), runtime.openedOptions.toList())
        assertTrue(logs.any { it.first == ServerLog.Level.INFO && "speculative decoding" in it.second }, logs.toString())
        // A plain load stays plain.
        backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4)
        assertEquals(EngineOptions(), runtime.openedOptions.last())
    }

    @Test
    fun `serving load whose options fail retries once without options`() = runTest {
        val runtime = FakeRuntime(failWithOptions = true)
        val options = EngineOptions(speculativeDecoding = true)
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, options = options)
        assertEquals(Accelerator.GPU, loaded.accelerator)
        // The whole chain with the options first (GPU, then CPU), then once plain.
        assertEquals(listOf(options, options, EngineOptions()), runtime.openedOptions.toList())
        assertEquals(listOf(Accelerator.GPU, Accelerator.CPU, Accelerator.GPU), runtime.opened.map { it.second })
        val warning = logs.last { it.first == ServerLog.Level.WARN }.second
        assertTrue("speculative decoding" in warning && "without engine options" in warning, warning)
        assertEquals("Model 'gemma' loaded on GPU with a fixed context of 1280 tokens", logs.last { it.first == ServerLog.Level.INFO }.second)
    }

    @Test
    fun `serving load fails as before when the plain retry fails too`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.CPU))
        val options = EngineOptions(ynnpack = true)
        val error = assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4, options = options)
        }
        assertEquals(listOf(options, EngineOptions()), runtime.openedOptions.toList())
        assertEquals(true, error.strict)
        assertEquals(Accelerator.CPU, error.accelerator)
    }

    @Test
    fun `strict load whose options fail does not retry without them`() = runTest {
        // Measurements must see the failure to record the option as unavailable.
        val runtime = FakeRuntime(failWithOptions = true)
        val options = EngineOptions(speculativeDecoding = true)
        assertFailsWith<BackendLoadException> {
            backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4, strict = true, options = options)
        }
        assertEquals(listOf(options), runtime.openedOptions.toList())
    }

    @Test
    fun `plain serving load that fails is not retried`() = runTest {
        val runtime = FakeRuntime(failOn = setOf(Accelerator.CPU))
        assertFailsWith<BackendLoadException> { backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.CPU, 4) }
        assertEquals(1, runtime.opened.size)
    }

    @Test
    fun `loading with other engine options drops the kept conversation`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.CPU, 4)
        backend.generate(request).toList()
        val kept = runtime.sessions.single().conversations.single()
        assertFalse(kept.closed)
        backend.load(model, Accelerator.CPU, 4, options = EngineOptions(ynnpack = true))
        assertTrue(kept.closed)
        assertTrue(runtime.sessions.first().closed)
        assertEquals(EngineOptions(ynnpack = true), runtime.openedOptions.last())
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

    private val cat = ImageInput.of(byteArrayOf(-1, -40, -1, 1), "image/jpeg")
    private val dog = ImageInput.of(byteArrayOf(-1, -40, -1, 2), "image/jpeg")
    private fun imageTurn(vararg messages: ChatMessage) = GenerationRequest(messages.toList())

    @Test
    fun `vision model opens the vision backend and images reach the engine as bytes`() = runTest {
        val runtime = FakeRuntime(vision = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 1280, vision = true, contextFixed = true), backend.load(model, Accelerator.GPU, 4))
        assertEquals(listOf(true), runtime.openedVision.toList())
        val events = backend.generate(imageTurn(ChatMessage(Role.USER, "What?", images = listOf(cat, dog)))).toList()
        assertEquals(Done(FinishReason.STOP, Usage(7, 2)), events.last())
        val conversation = runtime.sessions.single().conversations.single()
        assertEquals(listOf(cat.sha256, dog.sha256), conversation.sent.single().imageHashes)
        assertTrue(conversation.sentImages.single().getValue(dog.sha256).bytes.contentEquals(dog.bytes))
    }

    @Test
    fun `text model opens no vision backend and refuses images`() = runTest {
        val runtime = FakeRuntime(vision = false)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 1280, vision = false, contextFixed = true), backend.load(model, Accelerator.GPU, 4))
        assertEquals(listOf(false), runtime.openedVision.toList())
        val error = assertFailsWith<EngineException.ImagesNotSupported> {
            backend.generate(imageTurn(ChatMessage(Role.USER, "What?", images = listOf(cat)))).toList()
        }
        assertEquals("gemma", error.modelId)
        assertEquals("images_not_supported", error.toApiError().code)
        // Nothing reached the engine, so no image was silently dropped.
        assertTrue(runtime.sessions.single().plans.isEmpty())
        // Text still works.
        assertEquals(Done(FinishReason.STOP, Usage(7, 2)), backend.generate(request).toList().last())
    }

    @Test
    fun `a text follow-up whose history holds an image is refused by a text session`() = runTest {
        val runtime = FakeRuntime(vision = false)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        assertFailsWith<EngineException.ImagesNotSupported> {
            backend.generate(
                imageTurn(ChatMessage(Role.USER, "What?", images = listOf(cat)), ChatMessage(Role.ASSISTANT, "A cat."), ChatMessage(Role.USER, "Sure?")),
            ).toList()
        }
        assertTrue(runtime.sessions.single().plans.isEmpty())
    }

    @Test
    fun `a vision executor failure at run time makes the session text-only`() = runTest {
        val runtime = FakeRuntime(vision = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        // What RealConversation throws for "Vision executor ..." (it does not know the model id).
        runtime.failBeforeOutput = EngineException.ImagesNotSupported(null)
        val error = assertFailsWith<EngineException.ImagesNotSupported> {
            backend.generate(imageTurn(ChatMessage(Role.USER, "What?", images = listOf(cat)))).toList()
        }
        assertEquals("gemma", error.modelId)
        runtime.failBeforeOutput = null
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("gemma" in warnings.single().second && "text-only" in warnings.single().second, warnings.toString())
        // Later image requests are refused at once, without a conversation and without another warning.
        val conversations = runtime.sessions.single().conversations.size
        assertEquals("gemma", assertFailsWith<EngineException.ImagesNotSupported> {
            backend.generate(imageTurn(ChatMessage(Role.USER, "And?", images = listOf(cat)))).toList()
        }.modelId)
        assertEquals(conversations, runtime.sessions.single().conversations.size)
        assertEquals(1, logs.count { it.first == ServerLog.Level.WARN })
        // Text still works; a new load tries vision again.
        assertEquals(Done(FinishReason.STOP, Usage(7, 2)), backend.generate(request).toList().last())
        assertEquals(true, backend.load(model, Accelerator.GPU, 4).vision)
    }

    @Test
    fun `vision init failure loads text only and logs a warning`() = runTest {
        val runtime = FakeRuntime(vision = true, failVisionInit = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        val loaded = backend.load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.GPU, 1280, vision = false, contextFixed = true), loaded)
        // Once with the vision backend, once without it on the same accelerator.
        assertEquals(listOf(Accelerator.GPU to true, Accelerator.GPU to false), runtime.opened.map { it.second }.zip(runtime.openedVision))
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("gemma" in warning && "without image support" in warning, warning)
        assertFailsWith<EngineException.ImagesNotSupported> {
            backend.generate(imageTurn(ChatMessage(Role.USER, "What?", images = listOf(cat)))).toList()
        }
    }

    @Test
    fun `a tier that fails with and without vision falls back to the next tier with vision`() = runTest {
        val runtime = FakeRuntime(vision = true, failOn = setOf(Accelerator.GPU))
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler)).load(model, Accelerator.GPU, 4)
        assertEquals(LoadedModel("gemma", Accelerator.CPU, 1280, vision = true, contextFixed = true), loaded)
        assertEquals(
            listOf(Accelerator.GPU to true, Accelerator.GPU to false, Accelerator.CPU to true),
            runtime.opened.map { it.second }.zip(runtime.openedVision),
        )
        assertTrue(logs.none { "without image support" in it.second }, logs.toString())
    }

    @Test
    fun `capabilities are read once per file version and a read failure means no vision`() = runTest {
        val file = java.io.File.createTempFile("model", ".litertlm").apply { writeText("v1"); deleteOnExit() }
        val onDisk = ModelFile("disk", file.path, file.length())
        val runtime = FakeRuntime(vision = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        assertEquals(ModelCapabilities(vision = true), backend.capabilities(onDisk))
        assertEquals(ModelCapabilities(vision = true), backend.capabilities(onDisk))
        assertEquals(1, runtime.visionReads.size)
        // A replaced file (new size and time) is read again.
        file.writeText("version 2")
        file.setLastModified(file.lastModified() + 5_000)
        backend.capabilities(onDisk)
        assertEquals(2, runtime.visionReads.size)

        val broken = backend(FakeRuntime(vision = null), StandardTestDispatcher(testScheduler))
        assertEquals(ModelCapabilities(vision = false), broken.capabilities(onDisk))
        assertEquals(ModelCapabilities(vision = false), broken.capabilities(onDisk))
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("disk" in warnings.single().second, warnings.toString())
        // A model whose file cannot be read loads without the vision backend.
        val brokenRuntime = FakeRuntime(vision = null)
        backend(brokenRuntime, StandardTestDispatcher(testScheduler)).load(onDisk, Accelerator.CPU, 4)
        assertEquals(listOf(false), brokenRuntime.openedVision.toList())
        file.delete()
    }

    @Test
    fun `a text follow-up after an image reuses the conversation and a changed image starts fresh`() = runTest {
        val runtime = FakeRuntime(vision = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val first = ChatMessage(Role.USER, "What is this?", images = listOf(cat))
        backend.generate(imageTurn(first)).toList()
        logs.clear()
        // The client resends the image with the history each turn.
        backend.generate(imageTurn(first, ChatMessage(Role.ASSISTANT, "Hallo"), ChatMessage(Role.USER, "And the colour?"))).toList()
        val session = runtime.sessions.single()
        assertEquals(1, session.conversations.size)
        assertEquals(LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, "And the colour?"), session.conversations.single().sent.last())
        assertTrue(logs.any { "Conversation reused" in it.second }, logs.toString())

        // The same turn with a different image in the history starts fresh and gets all images.
        val changed = ChatMessage(Role.USER, "What is this?", images = listOf(dog))
        backend.generate(imageTurn(changed, ChatMessage(Role.ASSISTANT, "Hallo"), ChatMessage(Role.USER, "And the colour?"))).toList()
        assertEquals(2, session.conversations.size)
        assertEquals(listOf(dog.sha256), session.plans[1].history.first().imageHashes)
        assertEquals(setOf(dog.sha256), session.plans[1].images.keys)
        assertTrue(logs.any { "history differs" in it.second }, logs.toString())
    }

    @Test
    fun `an unreadable image is reported as such and not taken for a reuse refusal`() = runTest {
        val runtime = FakeRuntime(vision = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val first = ChatMessage(Role.USER, "Hi")
        backend.generate(imageTurn(first)).toList()
        runtime.failContinuedSend = EngineException.ImageUnreadable()
        logs.clear()
        val error = assertFailsWith<EngineException.ImageUnreadable> {
            backend.generate(
                imageTurn(first, ChatMessage(Role.ASSISTANT, "Hallo"), ChatMessage(Role.USER, "And this?", images = listOf(cat))),
            ).toList()
        }
        assertEquals("unsupported_image", error.toApiError().code)
        assertTrue(logs.none { "reuse refused" in it.second }, logs.toString())
        // Only the reused conversation was tried; the next request may keep conversations again.
        assertEquals(1, runtime.sessions.single().conversations.size)
        runtime.failContinuedSend = null
        backend.generate(imageTurn(ChatMessage(Role.USER, "Hi"))).toList()
        backend.generate(imageTurn(ChatMessage(Role.USER, "Hi"), ChatMessage(Role.ASSISTANT, "Hallo"), ChatMessage(Role.USER, "Ok"))).toList()
        assertTrue(logs.any { "Conversation reused" in it.second }, logs.toString())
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
        // The retry starts fresh and keeps nothing; the failed attempt's conversation is gone too.
        val conversations = runtime.sessions.single().conversations
        assertTrue(conversations[0].closed)
        assertEquals(emptyList(), runtime.sessions.single().alive)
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
    fun `template rejection retries once with the ChatML fallback and warns`() = runTest {
        val runtime = FakeRuntime(rejectTemplate = { it.chatTemplate == null })
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(request).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val session = runtime.sessions.single()
        assertEquals(listOf(null, chatMlFallbackTemplate()), session.plans.map { it.chatTemplate })
        assertEquals(session.plans[0].copy(chatTemplate = null), session.plans[1].copy(chatTemplate = null))
        // The failed attempt's conversation is closed; only the answering one is alive (kept).
        assertTrue(session.conversations[0].closed)
        assertEquals(listOf(session.conversations[1]), session.alive)
        val warnings = logs.filter { it.first == ServerLog.Level.WARN }.map { it.second }
        assertEquals(
            listOf("Model 'gemma': its chat template does not work with this runtime; using the built-in ChatML template until it is unloaded"),
            warnings,
        )
    }

    @Test
    fun `the ChatML fallback is kept for later requests without another warning`() = runTest {
        val runtime = FakeRuntime(rejectTemplate = { it.chatTemplate == null })
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(request).toList()
        logs.clear()
        val events = backend.generate(GenerationRequest(listOf(ChatMessage(Role.USER, "Another question")))).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val plans = runtime.sessions.single().plans
        assertEquals(3, plans.size)
        assertEquals(chatMlFallbackTemplate(), plans[2].chatTemplate)
        assertEquals(0, logs.count { it.first == ServerLog.Level.WARN })
    }

    @Test
    fun `a failing ChatML fallback surfaces as internal_error without a third attempt`() = runTest {
        val runtime = FakeRuntime(rejectTemplate = { true })
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val error = assertFailsWith<TemplateRejectedException> { backend.generate(request).toList() }
        assertEquals("internal_error", error.toApiError().code)
        val session = runtime.sessions.single()
        assertEquals(listOf(null, chatMlFallbackTemplate()), session.plans.map { it.chatTemplate })
        assertEquals(emptyList(), session.alive)
    }

    @Test
    fun `a template rejection after output was streamed is not retried`() = runTest {
        val runtime = FakeRuntime(failSend = TemplateRejectedException("Failed to apply template: late", IllegalStateException("native")))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        assertFailsWith<TemplateRejectedException> { backend.generate(request).toList() }
        assertEquals(listOf<String?>(null), runtime.sessions.single().plans.map { it.chatTemplate })
        assertEquals(0, logs.count { it.first == ServerLog.Level.WARN })
    }

    @Test
    fun `a new load forgets the ChatML fallback`() = runTest {
        val runtime = FakeRuntime(rejectTemplate = { it.chatTemplate == null })
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(request).toList()
        backend.unload()
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(request).toList()
        // A load without an unload before it forgets it as well.
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(request).toList()
        runtime.sessions.forEach { assertEquals(listOf(null, chatMlFallbackTemplate()), it.plans.map { p -> p.chatTemplate }) }
        assertEquals(3, logs.count { it.first == ServerLog.Level.WARN && "ChatML" in it.second })
    }

    @Test
    fun `tools rejected after the template fallback are retried with the fallback`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1, rejectTemplate = { it.chatTemplate == null })
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        val events = backend.generate(toolRequest).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val plans = runtime.sessions.single().plans
        assertEquals(listOf(null, chatMlFallbackTemplate(), chatMlFallbackTemplate()), plans.map { it.chatTemplate })
        assertEquals(listOf(toolRequest.tools, toolRequest.tools, emptyList()), plans.map { it.tools })
        assertEquals(2, logs.count { it.first == ServerLog.Level.WARN })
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

    // --- Conversation reuse ---

    private fun user(text: String) = ChatMessage(Role.USER, text)
    private fun assistant(text: String) = ChatMessage(Role.ASSISTANT, text)
    private fun userSpec(text: String) = LiteRtMessageSpec(LiteRtMessageSpec.Kind.USER, text)
    private val firstTurn = GenerationRequest(listOf(user("Hi")))

    /** The second turn of [firstTurn]: the fake's answer is always "Hallo". */
    private val secondTurn = GenerationRequest(listOf(user("Hi"), assistant("Hallo"), user("And?")))
    private val thirdTurn = GenerationRequest(secondTurn.messages + assistant("Hallo") + user("More?"))
    private fun infos() = logs.filter { it.first == ServerLog.Level.INFO && it.second.startsWith("Conversation") }.map { it.second }

    @Test
    fun `second request sends only the new message`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        val events = backend.generate(secondTurn).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(16, 2, reusedTokens = 9))), events)
        backend.generate(thirdTurn).toList()
        val session = runtime.sessions.single()
        assertEquals(1, session.conversations.size)
        assertEquals(listOf(userSpec("Hi"), userSpec("And?"), userSpec("More?")), session.conversations.single().sent)
        assertFalse(session.conversations.single().closed)
    }

    @Test
    fun `tool results continue the conversation that made the calls`() = runTest {
        val runtime = FakeRuntime(chunks = emptyList(), toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(toolRequest).toList()
        // The client echoes the call with an id of its own and its own key order.
        val echoed = ToolCall("call_client", "get_weather", """{ "city": "Berlin" }""")
        val followUp = toolRequest.copy(
            messages = toolRequest.messages + ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(echoed)) +
                ChatMessage(Role.TOOL, """{"t":21}""", toolCallId = "call_client", toolName = "get_weather"),
        )
        backend.generate(followUp).toList()
        val conversation = runtime.sessions.single().conversations.single()
        assertEquals(2, conversation.sent.size)
        assertEquals(LastMessage.ToolResults(listOf(ClientToolResult("get_weather", """{"t":21}"""))).toMessageSpec(), conversation.sent[1])
    }

    @Test
    fun `prompt tokens count kept plus new and report the kept ones as reused`() = runTest {
        val runtime = FakeRuntime(usage = 7 to 2)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        assertEquals(Usage(7, 2), (backend.generate(firstTurn).toList().last() as Done).usage)
        // 9 tokens kept (7 read + 2 generated), 7 newly read.
        assertEquals(Usage(16, 2, reusedTokens = 9), (backend.generate(secondTurn).toList().last() as Done).usage)
        assertEquals(Usage(25, 2, reusedTokens = 18), (backend.generate(thirdTurn).toList().last() as Done).usage)
    }

    @Test
    fun `log line says reused or fresh`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.generate(secondTurn).toList()
        backend.generate(GenerationRequest(listOf(user("Other chat")))).toList()
        backend.generate(GenerationRequest(listOf(user("Other chat")), maxTokens = 50)).toList()
        assertEquals(
            listOf(
                "Conversation started fresh (first request)",
                "Conversation reused: 9 history tokens not read again",
                "Conversation started fresh (history differs)",
                "Conversation started fresh (settings differ)",
            ),
            infos(),
        )
    }

    @Test
    fun `cancelled request drops the kept conversation`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        runtime.endless = true
        assertEquals(Token("Hal"), backend.generate(secondTurn).first())
        val session = runtime.sessions.single()
        assertEquals(1, session.cancelled)
        assertEquals(emptyList(), session.alive)
        runtime.endless = false
        logs.clear()
        backend.generate(secondTurn).toList()
        assertEquals(2, session.conversations.size)
        assertEquals(listOf(userSpec("And?")), session.conversations[1].sent)
        assertEquals(listOf("Conversation started fresh (previous request did not finish)"), infos())
    }

    @Test
    fun `limit-cut request drops it`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        // A stop sequence ends the answer early: the kept conversation would hold more than the client got.
        val cut = backend.generate(firstTurn).withLimits(null, listOf("lo")).toList()
        assertEquals(Done(FinishReason.STOP, null), cut.last())
        val session = runtime.sessions.single()
        assertEquals(emptyList(), session.alive)
        logs.clear()
        backend.generate(GenerationRequest(listOf(user("Hi"), assistant("Hal"), user("And?")))).toList()
        assertEquals(listOf("Conversation started fresh (previous request did not finish)"), infos())
    }

    @Test
    fun `answer cut at max tokens drops it`() = runTest {
        val runtime = FakeRuntime(usage = 7 to 2)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val first = backend.generate(firstTurn.copy(maxTokens = 2)).toList()
        assertEquals(Done(FinishReason.LENGTH, Usage(7, 2)), first.last())
        assertEquals(emptyList(), runtime.sessions.single().alive)
        logs.clear()
        backend.generate(secondTurn.copy(maxTokens = 2)).toList()
        assertEquals(listOf("Conversation started fresh (previous request did not finish)"), infos())
    }

    @Test
    fun `a collector that stops at Done keeps the conversation`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        // withLimits stops collecting at Done, which aborts the backend's flow right there.
        backend.generate(firstTurn).withLimits(null, listOf("zzz")).toList()
        backend.generate(secondTurn).withLimits(null, listOf("zzz")).toList()
        assertEquals(1, runtime.sessions.single().conversations.size)
    }

    @Test
    fun `failure drops it`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        runtime.failSend = IllegalStateException("native crash")
        assertFailsWith<IllegalStateException> { backend.generate(secondTurn).toList() }
        val session = runtime.sessions.single()
        assertEquals(emptyList(), session.alive)
        runtime.failSend = null
        logs.clear()
        backend.generate(secondTurn).toList()
        assertEquals(2, session.conversations.size)
        assertEquals(listOf("Conversation started fresh (previous request did not finish)"), infos())
    }

    @Test
    fun `unload drops it`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.unload()
        assertEquals(listOf("open conversation 0", "close conversation 0", "close session 0"), runtime.events.toList())
    }

    @Test
    fun `loading another model drops it`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.load(model.copy(id = "zwei"), Accelerator.GPU, 4)
        assertEquals(listOf("open conversation 0", "close conversation 0", "close session 0"), runtime.events.toList())
        logs.clear()
        backend.generate(secondTurn).toList()
        assertEquals(listOf("Conversation started fresh (first request)"), infos())
        assertEquals(1, runtime.sessions[1].conversations.size)
    }

    @Test
    fun `switch off opens and closes a conversation per request`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler), reuse = { false })
        backend.load(model, Accelerator.GPU, 4)
        assertEquals(Usage(7, 2), (backend.generate(firstTurn).toList().last() as Done).usage)
        assertEquals(Usage(7, 2), (backend.generate(secondTurn).toList().last() as Done).usage)
        val session = runtime.sessions.single()
        assertEquals(2, session.conversations.size)
        assertEquals(emptyList(), session.alive)
        assertEquals(listOf(userSpec("Hi")), session.conversations[0].sent)
        assertEquals(listOf(userSpec("And?")), session.conversations[1].sent)
        assertEquals(listOf(userSpec("Hi"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo")), session.plans[1].history)
        assertEquals(listOf("Conversation started fresh (reuse switched off)", "Conversation started fresh (reuse switched off)"), infos())
    }

    @Test
    fun `switching off drops the kept conversation`() = runTest {
        val runtime = FakeRuntime()
        var reuse = true
        val backend = backend(runtime, StandardTestDispatcher(testScheduler), reuse = { reuse })
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        reuse = false
        backend.generate(secondTurn).toList()
        val session = runtime.sessions.single()
        assertEquals(2, session.conversations.size)
        assertEquals(emptyList(), session.alive)
    }

    @Test
    fun `full context starts fresh`() = runTest {
        val runtime = FakeRuntime(usage = 7 to 2)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        // 1280 context tokens: 9 kept + the new message + 1260 reserved for the answer do not fit.
        backend.generate(firstTurn.copy(maxTokens = 1260)).toList()
        logs.clear()
        backend.generate(secondTurn.copy(maxTokens = 1260)).toList()
        // The numbers show why: a large max_tokens alone can use up the room ("And?" is estimated at 18 tokens).
        assertEquals(listOf("Conversation started fresh (context full: 9 kept + ~18 new + 1260 max output tokens > 1280 context tokens)"), infos())
        val session = runtime.sessions.single()
        assertEquals(2, session.conversations.size)
        assertEquals(listOf(session.conversations[1]), session.alive)
    }

    @Test
    fun `two clients alternating keep at most one conversation`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val a = GenerationRequest(listOf(user("A")))
        val b = GenerationRequest(listOf(user("B")))
        backend.generate(a).toList()
        backend.generate(b).toList()
        backend.generate(GenerationRequest(a.messages + assistant("Hallo") + user("A2"))).toList()
        backend.generate(GenerationRequest(b.messages + assistant("Hallo") + user("B2"))).toList()
        val session = runtime.sessions.single()
        assertEquals(4, session.conversations.size)
        assertEquals(1, session.alive.size)
        // Every fresh conversation got the full history of its own client.
        assertEquals(listOf(userSpec("B"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo")), session.plans[3].history)
        assertEquals(listOf(userSpec("B2")), session.conversations[3].sent)
    }

    @Test
    fun `tool calls dropped because no tools were offered are not kept`() = runTest {
        val runtime = FakeRuntime(toolCalls = listOf(call), callsWithoutTools = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        assertEquals(emptyList(), runtime.sessions.single().alive)
    }

    @Test
    fun `reuse refused by the engine falls back to a fresh conversation`() = runTest {
        // LiteRT-LM needs a whole prefill work group of free KV entries, e.g. 1024 for granite-350m.
        val runtime = FakeRuntime(failContinuedSend = IllegalStateException("Chosen prefill work group size exceeds available state entries (584)."))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        logs.clear()
        val events = backend.generate(secondTurn).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        val session = runtime.sessions.single()
        assertEquals(2, session.conversations.size)
        assertTrue(session.conversations[0].closed)
        // The engine will refuse again: the answer's conversation is not kept.
        assertEquals(emptyList(), session.alive)
        assertEquals(listOf(userSpec("Hi"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo")), session.plans[1].history)
        assertEquals(listOf(userSpec("And?")), session.conversations[1].sent)
        assertEquals(listOf("Conversation reused: 9 history tokens not read again"), infos())
        val warning = logs.single { it.first == ServerLog.Level.WARN }.second
        assertTrue("reuse refused by the engine" in warning && "reading the full history again" in warning, warning)
        assertTrue("not kept for this model until it is loaded again" in warning, warning)
        assertTrue("prefill work group" in logErrors.last().message.orEmpty(), logErrors.toString())
    }

    @Test
    fun `a failure after output of a reused conversation is not retried`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        runtime.failSend = IllegalStateException("late")
        // The text went out before the failure: answering again would append a second answer.
        assertFailsWith<IllegalStateException> { backend.generate(secondTurn).toList() }
        assertEquals(1, runtime.sessions.single().conversations.size)
        assertEquals(emptyList(), runtime.sessions.single().alive)
    }

    @Test
    fun `retry without tools keeps nothing for the next request`() = runTest {
        val runtime = FakeRuntime(rejectTools = 1)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(toolRequest).toList()
        logs.clear()
        backend.generate(toolRequest.copy(messages = toolRequest.messages + assistant("Hallo") + user("And?"))).toList()
        val session = runtime.sessions.single()
        assertEquals(3, session.conversations.size)
        assertEquals(listOf("Conversation started fresh (first request)"), infos())
    }

    @Test
    fun `a reused send passes the tool choice`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val forced = ToolChoiceSpec.Function("get_weather")
        backend.generate(toolRequest.copy(toolChoice = forced)).toList()
        backend.generate(toolRequest.copy(messages = toolRequest.messages + assistant("Hallo") + user("And?"), toolChoice = forced)).toList()
        val conversation = runtime.sessions.single().conversations.single()
        assertEquals(listOf<ToolChoiceSpec?>(forced, forced), conversation.toolChoices.toList())
    }

    @Test
    fun `Open WebUI style history reuses when trimmed and starts fresh when altered`() = runTest {
        val runtime = FakeRuntime(chunks = listOf("\nHal", "lo  \n"))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val system = ChatMessage(Role.SYSTEM, "You are helpful.")
        backend.generate(GenerationRequest(listOf(system, user("Hi")))).toList()
        // Open WebUI sends the whole history again, the answer trimmed.
        backend.generate(GenerationRequest(listOf(system, user("Hi"), assistant("Hallo"), user("And?")))).toList()
        val session = runtime.sessions.single()
        assertEquals(1, session.conversations.size)
        assertEquals(listOf(userSpec("Hi"), userSpec("And?")), session.conversations[0].sent)
        // The user edits the earlier answer (or reasoning was removed): fresh, with the full history.
        logs.clear()
        val altered = listOf(system, user("Hi"), assistant("Hallo"), user("And?"), assistant("Hallo, edited"), user("More?"))
        backend.generate(GenerationRequest(altered)).toList()
        assertEquals(listOf("Conversation started fresh (history differs)"), infos())
        assertEquals(2, session.conversations.size)
        assertTrue(session.conversations[0].closed)
        assertEquals(
            listOf(userSpec("Hi"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo"), userSpec("And?"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo, edited")),
            session.plans[1].history,
        )
        assertEquals("You are helpful.", session.plans[1].systemInstruction)
        assertEquals(listOf(userSpec("More?")), session.conversations[1].sent)
    }

    @Test
    fun `text before a tool call is part of the kept content`() = runTest {
        val runtime = FakeRuntime(toolCalls = listOf(call))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        val result = ChatMessage(Role.TOOL, """{"t":21}""", toolCallId = "call_abc", toolName = "get_weather")
        backend.generate(toolRequest).toList()
        // The client sends the text back with the call: reuse.
        backend.generate(toolRequest.copy(messages = toolRequest.messages + ChatMessage(Role.ASSISTANT, "Hallo", toolCalls = listOf(call)) + result)).toList()
        val session = runtime.sessions.single()
        assertEquals(1, session.conversations.size)
        // Without the text (the reply now ended in another call): fresh.
        backend.generate(toolRequest).toList()
        logs.clear()
        backend.generate(toolRequest.copy(messages = toolRequest.messages + ChatMessage(Role.ASSISTANT, "", toolCalls = listOf(call)) + result)).toList()
        assertEquals(listOf("Conversation started fresh (history differs)"), infos())
    }

    @Test
    fun `after the engine refused reuse the session keeps nothing until the next load`() = runTest {
        val runtime = FakeRuntime(failContinuedSend = IllegalStateException("Chosen prefill work group size exceeds available state entries (584)."))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.generate(secondTurn).toList()
        logs.clear()
        logErrors.clear()
        val events = backend.generate(thirdTurn).toList()
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), events)
        // No failed reused send and no second WARN: one fresh conversation that reads the full history.
        assertEquals(listOf("Conversation started fresh (reuse not supported by this model)"), infos())
        assertEquals(emptyList(), logs.filter { it.first == ServerLog.Level.WARN })
        assertEquals(emptyList(), logErrors.toList())
        val session = runtime.sessions.single()
        assertEquals(3, session.conversations.size)
        assertEquals(listOf(userSpec("More?")), session.conversations[2].sent)
        assertEquals(emptyList(), session.alive)
        // A new load forgets the refusal.
        runtime.failContinuedSend = null
        backend.load(model, Accelerator.GPU, 4)
        logs.clear()
        backend.generate(firstTurn).toList()
        backend.generate(secondTurn).toList()
        assertEquals(listOf("Conversation started fresh (first request)", "Conversation reused: 9 history tokens not read again"), infos())
    }

    @Test
    fun `a reply with channel content is not kept and the next request starts fresh`() = runTest {
        // A template that thinks by default puts the reasoning into a channel: the client never gets it and sends
        // back only the text, which matches, but the kept conversation would still hold the reasoning.
        val runtime = FakeRuntime(channelContent = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        assertEquals(listOf(Token("Hal"), Token("lo"), Done(FinishReason.STOP, Usage(7, 2))), backend.generate(firstTurn).toList())
        val session = runtime.sessions.single()
        assertEquals(emptyList(), session.alive)
        logs.clear()
        backend.generate(secondTurn).toList()
        assertEquals(listOf("Conversation started fresh (previous answer had hidden reasoning)"), infos())
        assertEquals(2, session.conversations.size)
        assertEquals(listOf(userSpec("Hi"), LiteRtMessageSpec(LiteRtMessageSpec.Kind.MODEL, "Hallo")), session.plans[1].history)
        assertEquals(listOf(userSpec("And?")), session.conversations[1].sent)
        // Without reasoning the next answer is kept again.
        runtime.channelContent = false
        backend.generate(thirdTurn).toList()
        backend.generate(GenerationRequest(thirdTurn.messages + assistant("Hallo") + user("Last?"))).toList()
        assertEquals("Conversation reused: 9 history tokens not read again", infos().last())
    }

    @Test
    fun `channel content alone is not output for the tool retry`() = runTest {
        // The engine fails on the tools after reasoning but before any text: nothing reached the client yet.
        val runtime = FakeRuntime(chunks = emptyList(), rejectTools = 1, rejectAfterText = true, channelContent = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(toolRequest).toList()
        assertTrue(logs.any { it.first == ServerLog.Level.WARN && "answering without tools" in it.second }, logs.toString())
        assertEquals(2, runtime.sessions.single().conversations.size)
    }

    // --- Side requests (Open WebUI's title, tags and follow-up prompts) ---

    private val titleTask = GenerationRequest(listOf(user("### Task:\nGenerate a concise title for the chat.\nUSER: Hi\nASSISTANT: Hallo")))

    @Test
    fun `a side request leaves the kept conversation for the next turn`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        assertEquals(Done(FinishReason.STOP, Usage(7, 2)), backend.generate(titleTask).toList().last())
        backend.generate(titleTask).toList()
        backend.generate(secondTurn).toList()
        val session = runtime.sessions.single()
        assertEquals(listOf(userSpec("Hi"), userSpec("And?")), session.conversations[0].sent)
        assertEquals(listOf(true, true), session.conversations.drop(1).map { it.closed })
        assertEquals(
            listOf(
                "Conversation started fresh (first request)",
                "Conversation started separately (side request)",
                "Conversation started separately (side request)",
                "Conversation reused: 9 history tokens not read again",
            ),
            infos(),
        )
    }

    @Test
    fun `only a single user message that starts with the task marker is a side request`() {
        fun side(vararg messages: ChatMessage) = GenerationRequest(messages.toList()).toConversationPlan { 1 }.isSideRequest()
        assertTrue(side(user("### Task:\nGenerate tags")))
        assertTrue(side(ChatMessage(Role.SYSTEM, "Be brief"), user("### Task:\nGenerate tags")))
        assertFalse(side(user("What does ### Task: mean?")))
        assertFalse(side(user("Hi"), assistant("Hallo"), user("### Task:\nGenerate tags")))
    }

    @Test
    fun `a cancelled or failed side request keeps the chat`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.generate(titleTask).first()
        runtime.failSend = IllegalStateException("boom")
        assertFailsWith<IllegalStateException> { backend.generate(titleTask).toList() }
        runtime.failSend = null
        backend.generate(secondTurn).toList()
        val session = runtime.sessions.single()
        assertEquals(listOf(session.conversations[0]), session.alive)
        assertEquals(2, session.conversations[0].sent.size)
    }

    @Test
    fun `without memory for a second conversation the kept one is closed and the side request answered`() = runTest {
        for (runtime in listOf(FakeRuntime(oneConversation = true), FakeRuntime(sendsAlone = true))) {
            logs.clear()
            val backend = backend(runtime, StandardTestDispatcher(testScheduler))
            backend.load(model, Accelerator.GPU, 4)
            backend.generate(firstTurn).toList()
            assertEquals(Done(FinishReason.STOP, Usage(7, 2)), backend.generate(titleTask).toList().last())
            backend.generate(secondTurn).toList()
            val session = runtime.sessions.single()
            assertTrue(session.conversations[0].closed)
            assertEquals(1, session.alive.size)
            assertTrue(logs.any { it.first == ServerLog.Level.WARN && "second conversation" in it.second }, logs.toString())
            assertEquals("Conversation started fresh (kept conversation closed for a side request)", infos().last())
        }
    }

    @Test
    fun `with reuse switched off a side request is a normal request`() = runTest {
        val runtime = FakeRuntime()
        val backend = backend(runtime, StandardTestDispatcher(testScheduler), reuse = { false })
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(titleTask).toList()
        assertEquals(listOf("Conversation started fresh (reuse switched off)"), infos())
        assertEquals(emptyList(), runtime.sessions.single().alive)
    }

    // --- Tools as text (Qwen3.5) ---

    private val qwen = ModelFile("qwen", "/models/Qwen3.5-2B_int8.litertlm", 1)
    private val qwenCall = "<tool_call>\n<function=get_weather>\n<parameter=city>\nBerlin\n</parameter>\n</function>\n</tool_call>"

    @Test
    fun `Qwen gets tools as text and its calls come back structured`() = runTest {
        val runtime = FakeRuntime(templateShowsTools = false, chunks = listOf("Moment.\n\n<tool", qwenCall.removePrefix("<tool")))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(qwen, Accelerator.GPU, 4)
        val events = backend.generate(toolRequest).toList()
        assertEquals("Moment.", events.filterIsInstance<Token>().joinToString("") { it.text })
        val made = events.filterIsInstance<GenerationEvent.ToolCalls>().single().calls.single()
        assertEquals("get_weather" to """{"city":"Berlin"}""", made.name to made.argumentsJson)
        assertEquals(FinishReason.TOOL_CALLS, (events.last() as Done).reason)

        // The result continues the same conversation, as text.
        backend.generate(
            toolRequest.copy(
                messages = toolRequest.messages + ChatMessage(Role.ASSISTANT, "Moment.", toolCalls = listOf(made)) +
                    ChatMessage(Role.TOOL, "21 °C", toolCallId = made.id, toolName = "get_weather"),
            ),
        ).toList()
        val session = runtime.sessions.single()
        val conversation = session.conversations.single()
        assertEquals(emptyList(), conversation.plan.tools)
        assertTrue("\"name\": \"get_weather\"" in conversation.plan.systemInstruction!!)
        assertEquals(userSpec("<tool_response>\n21 °C\n</tool_response>"), conversation.sent[1])
        assertEquals(listOf<ToolChoiceSpec?>(null, null), conversation.toolChoices.toList())
        assertEquals(1, session.toolChecks)
    }

    @Test
    fun `tools stay with the engine for other models and templates that show them`() = runTest {
        for ((file, shows) in listOf(model to false, qwen to true)) {
            val runtime = FakeRuntime(templateShowsTools = shows, chunks = listOf(qwenCall))
            val backend = backend(runtime, StandardTestDispatcher(testScheduler))
            backend.load(file, Accelerator.GPU, 4)
            assertEquals(Token(qwenCall), backend.generate(toolRequest).toList().first())
            assertEquals(toolRequest.tools, runtime.sessions.single().plans.single().tools)
        }
    }

    @Test
    fun `a Qwen chat without tools is untouched`() = runTest {
        val runtime = FakeRuntime(templateShowsTools = false, chunks = listOf("a ", qwenCall))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(qwen, Accelerator.GPU, 4)
        assertEquals(listOf(Token("a "), Token(qwenCall)), backend.generate(firstTurn).toList().dropLast(1))
        assertEquals(0, runtime.sessions.single().toolChecks)
    }

    @Test
    fun `an unusable Qwen call is passed on as text with a warning`() = runTest {
        val broken = qwenCall.replace("get_weather", "nope")
        val runtime = FakeRuntime(templateShowsTools = false, chunks = listOf(broken))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(qwen, Accelerator.GPU, 4)
        assertEquals(listOf(Token(broken), Done(FinishReason.STOP, Usage(7, 2))), backend.generate(toolRequest).toList())
        assertTrue(logs.any { it.first == ServerLog.Level.WARN && "passed on as text" in it.second })
    }

    // --- True context size ---

    @Test
    fun `Qwen3_5 is loaded with its real context whatever the setting says`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true)
        val loaded = backend(runtime, StandardTestDispatcher(testScheduler), context = { 16384 }).load(qwen, Accelerator.GPU, 4)
        assertEquals(listOf<Int?>(4096), runtime.openedContext.toList())
        assertEquals(4096, loaded.contextTokens)
        assertTrue(loaded.contextFixed)
        assertTrue(logs.any { it.second.endsWith("with a fixed context of 4096 tokens") }, logs.toString())
    }

    @Test
    fun `a smaller limit reported by the engine counts for reuse from then on`() = runTest {
        val runtime = FakeRuntime(dynamicContext = true)
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        runtime.failBeforeOutput = EngineException.ContextLengthExceeded(20)
        assertFailsWith<EngineException.ContextLengthExceeded> { backend.generate(GenerationRequest(listOf(user("long")))).toList() }
        runtime.failBeforeOutput = null
        backend.generate(firstTurn).toList()
        backend.generate(secondTurn).toList()
        assertEquals("Conversation started fresh (context full: 9 kept + ~18 new + 0 max output tokens > 20 context tokens)", infos().last())
    }

    @Test
    fun `a full kept conversation starts fresh and reuse stays on`() = runTest {
        val runtime = FakeRuntime(failContinuedSend = EngineException.ContextLengthExceeded(1280))
        val backend = backend(runtime, StandardTestDispatcher(testScheduler))
        backend.load(model, Accelerator.GPU, 4)
        backend.generate(firstTurn).toList()
        backend.generate(secondTurn).toList()
        assertEquals("Conversation started fresh (context full)", infos().last())
        runtime.failContinuedSend = null
        backend.generate(thirdTurn).toList()
        assertEquals("Conversation reused: 9 history tokens not read again", infos().last())
    }
}
