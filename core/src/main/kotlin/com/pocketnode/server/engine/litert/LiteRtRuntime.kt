package com.pocketnode.server.engine.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolChoice
import com.google.ai.edge.litertlm.tool
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import com.google.ai.edge.litertlm.ToolCall as LtToolCall

/** The only place that touches LiteRT-LM classes. Replaceable in tests. */
interface LiteRtRuntime {
    /**
     * Loads the model. Blocks and throws on errors. [npuLibraryDir] is the directory with the vendor's NPU libraries.
     * [log] receives problems the session notices on its own.
     */
    fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String? = null,
        log: ServerLog = ServerLog.Stderr,
    ): LiteRtSession
}

/** What a session produces: text chunks and, at most once per generation, the model's tool calls. */
sealed interface SessionOutput {
    data class Text(val text: String) : SessionOutput

    data class ToolCalls(val calls: List<ToolCall>) : SessionOutput
}

interface LiteRtSession : AutoCloseable {
    /** Size of the context window in tokens, 0 if unknown. */
    val contextTokens: Int

    /**
     * Cold flow of text chunks and tool calls. Cancellation stops the generation in the engine.
     * After the last output [onDone] is called with the token counts (`null` if unknown).
     * Throws [ToolsRejectedException] if the engine rejects the plan's tools (only when the plan has tools).
     */
    fun generate(plan: ConversationPlan, onDone: (promptTokens: Int?, completionTokens: Int?) -> Unit): Flow<SessionOutput>
}

@OptIn(ExperimentalApi::class)
object RealLiteRtRuntime : LiteRtRuntime {
    override fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String?,
        log: ServerLog,
    ): LiteRtSession {
        // Without this switch the engine reports no token counts (checked with 0.20.0).
        ExperimentalFlags.enableBenchmark = true
        val backend = when (accelerator) {
            Accelerator.CPU -> Backend.CPU(threadCount = cpuThreads)
            Accelerator.GPU -> Backend.GPU()
            Accelerator.NPU -> Backend.NPU(
                nativeLibraryDir = npuLibraryDir ?: throw IllegalArgumentException("No NPU library directory set"),
            )
        }
        val modelContext = runCatching { ModelInfo.from(modelPath).use { it.maxContextTokens() } }.getOrDefault(0)
        val engine = Engine(
            EngineConfig(modelPath = modelPath, backend = backend, maxNumTokens = maxTokens, cacheDir = cacheDir),
        )
        try {
            engine.initialize()
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        val context = if (maxTokens != null && modelContext > 0) minOf(maxTokens, modelContext) else maxTokens ?: modelContext
        return RealSession(engine, context, log)
    }
}

// Token counts are only available through the experimental benchmark API.
@OptIn(ExperimentalApi::class)
private class RealSession(
    private val engine: Engine,
    override val contextTokens: Int,
    private val log: ServerLog,
) : LiteRtSession {
    override fun generate(plan: ConversationPlan, onDone: (Int?, Int?) -> Unit): Flow<SessionOutput> = flow {
        val withTools = plan.tools.isNotEmpty()
        val conversation = try {
            engine.createConversation(
                ConversationConfig(
                    systemInstruction = plan.systemInstruction?.let { Contents.of(it) },
                    initialMessages = plan.history.map { it.toLiteRt() },
                    tools = plan.tools.map { tool(ClientTool(it, log)) },
                    samplerConfig = plan.sampler.let { SamplerConfig(it.topK, it.topP, it.temperature, it.seed) },
                    // The client executes tools; the engine must hand the calls back instead of running them.
                    automaticToolCalling = false,
                    maxOutputToken = plan.maxOutputTokens,
                ),
            )
        } catch (e: LiteRtLmJniException) {
            if (withTools && isToolRejectionMessage(e.message)) throw ToolsRejectedException(e.message.orEmpty(), e)
            throw e
        }
        try {
            val message = plan.last.toMessageSpec().toLiteRt()
            // Without tools the engine's default tool choice is used, exactly as before tool support.
            val messages = plan.toolChoice?.let { conversation.sendMessageAsync(message, toolChoice = it.toLiteRt()) }
                ?: conversation.sendMessageAsync(message)
            messages.collect { reply ->
                val text = reply.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                if (text.isNotEmpty()) emit(SessionOutput.Text(text))
                if (reply.toolCalls.isNotEmpty()) {
                    emit(SessionOutput.ToolCalls(reply.toolCalls.map { LiteRtToolCallSpec(it.name, it.arguments).toToolCall() }))
                }
            }
            val info = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            onDone(info?.lastPrefillTokenCount?.takeIf { it > 0 }, info?.lastDecodeTokenCount?.takeIf { it > 0 })
        } catch (e: CancellationException) {
            runCatching { conversation.cancelProcess() }
            throw e
        } catch (e: LiteRtLmJniException) {
            // 0.20.0 reports inputs that are too long as "Input token ids are too long. Exceeding the maximum number of tokens …".
            if (e.message.orEmpty().contains("too long", ignoreCase = true)) {
                throw EngineException.ContextLengthExceeded(contextTokens)
            }
            if (withTools && isToolRejectionMessage(e.message)) throw ToolsRejectedException(e.message.orEmpty(), e)
            throw e
        } finally {
            conversation.close()
        }
    }

    override fun close() = engine.close()
}

/** Translates the pure message description into a LiteRT-LM message. */
internal fun LiteRtMessageSpec.toLiteRt(): Message = when (kind) {
    LiteRtMessageSpec.Kind.USER -> Message.user(text)
    LiteRtMessageSpec.Kind.SYSTEM -> Message.system(text)
    LiteRtMessageSpec.Kind.MODEL ->
        if (toolCalls.isEmpty()) {
            Message.model(text)
        } else {
            Message.model(
                contents = if (text.isEmpty()) Contents.of(emptyList()) else Contents.of(text),
                toolCalls = toolCalls.map { LtToolCall(it.name, it.arguments) },
            )
        }
    LiteRtMessageSpec.Kind.TOOL -> {
        require(toolResponses.isNotEmpty()) { "A tool message needs at least one tool response" }
        // One message with all responses, as LiteRT-LM's own Conversation.handleToolCalls builds it.
        Message.tool(Contents.of(toolResponses.map { Content.ToolResponse(it.name, it.value) }))
    }
}

internal fun ToolChoiceSpec.toLiteRt(): ToolChoice = when (this) {
    ToolChoiceSpec.Auto -> ToolChoice.Auto
    // Not used by plans (they turn 'none' into "no tools"), kept for a complete mapping.
    ToolChoiceSpec.None -> ToolChoice.None
    ToolChoiceSpec.Required -> ToolChoice.Required
    is ToolChoiceSpec.Function -> ToolChoice.ForcedFunction(name)
}

/**
 * A client-side tool as LiteRT-LM sees it: only its description. PocketNode never executes tools
 * (`automaticToolCalling = false`), so [execute] is never called; if it is, it logs and returns an error.
 */
internal class ClientTool(private val spec: ToolSpec, private val log: ServerLog) : OpenApiTool {
    private val description = spec.toToolDescriptionJson()

    override fun getToolDescriptionJsonString(): String = description

    override fun execute(paramsJsonString: String): String {
        log.log(ServerLog.Level.ERROR, "LiteRT-LM tried to execute the client tool '${spec.name}'; PocketNode never executes tools", null)
        return """{"error":"PocketNode does not execute tools"}"""
    }
}
