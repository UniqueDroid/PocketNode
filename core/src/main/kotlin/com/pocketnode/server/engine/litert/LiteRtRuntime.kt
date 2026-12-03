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
import com.google.ai.edge.litertlm.SamplerConfig
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** The only place that touches LiteRT-LM classes. Replaceable in tests. */
interface LiteRtRuntime {
    /** Loads the model. Blocks and throws on errors. [npuLibraryDir] is the directory with the vendor's NPU libraries. */
    fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String? = null,
    ): LiteRtSession
}

interface LiteRtSession : AutoCloseable {
    /** Size of the context window in tokens, 0 if unknown. */
    val contextTokens: Int

    /**
     * Cold flow of text chunks. Cancellation stops the generation in the engine.
     * After the last chunk [onDone] is called with the token counts (`null` if unknown).
     */
    fun generate(plan: ConversationPlan, onDone: (promptTokens: Int?, completionTokens: Int?) -> Unit): Flow<String>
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
        return RealSession(engine, context)
    }
}

// Token counts are only available through the experimental benchmark API.
@OptIn(ExperimentalApi::class)
private class RealSession(private val engine: Engine, override val contextTokens: Int) : LiteRtSession {
    override fun generate(plan: ConversationPlan, onDone: (Int?, Int?) -> Unit): Flow<String> = flow {
        val conversation = engine.createConversation(
            ConversationConfig(
                systemInstruction = plan.systemInstruction?.let { Contents.of(it) },
                initialMessages = plan.history.map { it.toLiteRt() },
                samplerConfig = plan.sampler.let { SamplerConfig(it.topK, it.topP, it.temperature, it.seed) },
                maxOutputToken = plan.maxOutputTokens,
            ),
        )
        try {
            conversation.sendMessageAsync(Message.user(plan.lastUserText)).collect { message ->
                val text = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                if (text.isNotEmpty()) emit(text)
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
            throw e
        } finally {
            conversation.close()
        }
    }

    override fun close() = engine.close()
}

private fun com.pocketnode.server.engine.ChatMessage.toLiteRt(): Message = when (role) {
    Role.USER -> Message.user(text)
    Role.ASSISTANT -> Message.model(text)
    Role.SYSTEM -> Message.system(text)
    // Tool messages are mapped properly in the LiteRT tool-calling task; plain requests never contain them.
    Role.TOOL -> Message.user(text)
}
