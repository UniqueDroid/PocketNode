package com.pocketnode.server.engine.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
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
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ToolChoice
import com.google.ai.edge.litertlm.tool
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.ImageInput
import com.pocketnode.server.engine.ToolCall
import com.pocketnode.server.engine.ToolChoiceSpec
import com.pocketnode.server.engine.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.Collections
import com.google.ai.edge.litertlm.ToolCall as LtToolCall

/** The only place that touches LiteRT-LM classes. Replaceable in tests. */
interface LiteRtRuntime {
    /**
     * Loads the model. Blocks and throws on errors. [maxTokens] is the context to request (`null`: the size the model file
     * sets; only models with a dynamic context, see [isDynamicContext], take another one). [npuLibraryDir] is the directory
     * with the vendor's NPU libraries.
     * [log] receives problems the session notices on its own. [options] apply to this engine only.
     * [vision] also starts the vision backend (only for models whose file has a vision encoder, see [hasVision]), so
     * the session's conversations can take images.
     */
    fun open(
        modelPath: String,
        accelerator: Accelerator,
        cpuThreads: Int,
        cacheDir: String?,
        maxTokens: Int?,
        npuLibraryDir: String? = null,
        log: ServerLog = ServerLog.Stderr,
        options: EngineOptions = EngineOptions(),
        vision: Boolean = false,
    ): LiteRtSession

    /** Whether the model file has a vision encoder. Reads the file; throws if it cannot be read. */
    fun hasVision(modelPath: String): Boolean = false

    /** Whether the model's context size can be chosen at load time. Reads the file; false if it cannot be read. */
    fun isDynamicContext(modelPath: String): Boolean = true
}

/** What a session produces: text chunks and, at most once per generation, the model's tool calls. */
sealed interface SessionOutput {
    data class Text(val text: String) : SessionOutput

    data class ToolCalls(val calls: List<ToolCall>) : SessionOutput

    /**
     * The reply carried content in a channel (e.g. reasoning of a template that thinks by default). The client never
     * receives it, so it cannot send it back, but the conversation's KV cache holds it. Not output for the client.
     */
    data object ChannelContent : SessionOutput
}

interface LiteRtSession : AutoCloseable {
    /** Size of the context window in tokens, 0 if unknown. */
    val contextTokens: Int

    /** The session was opened without a requested context: the model file sets [contextTokens]. */
    val contextFixed: Boolean get() = false

    /**
     * Opens a conversation with the plan's system instruction, history, tools, sampler and output limit.
     * The plan's last message is not sent; that is [LiteRtConversation.send]'s job.
     * Throws [ToolsRejectedException] if the engine rejects the plan's tools (only when the plan has tools), and
     * [TemplateRejectedException] if it cannot apply the chat template.
     * [close] also closes conversations that are still open.
     */
    fun openConversation(plan: ConversationPlan): LiteRtConversation

    /** Whether the model's chat template shows tools to the model. Many templates silently ignore them. */
    fun rendersTools(): Boolean = true
}

/** One LiteRT-LM conversation and its KV cache. Every [send] appends the message and the reply to it. */
interface LiteRtConversation : AutoCloseable {
    /** Tokens the conversation holds (preface, messages and replies so far); `null` if unknown. */
    fun tokenCount(): Int?

    /**
     * Cold flow of text chunks and tool calls for [message]; [images] holds the bytes of its images by SHA-256.
     * [toolChoice] is passed only when not `null`.
     * After the last output [onDone] is called with the tokens read for this message and the tokens generated
     * (`null` if unknown). Cancellation stops the generation in the engine; the conversation stays open,
     * the caller closes it. Throws [ToolsRejectedException] if the engine rejects the conversation's tools,
     * [TemplateRejectedException] if it cannot apply the chat template, and the exceptions of [imageErrorOf] for images
     * the engine cannot use.
     */
    fun send(
        message: LiteRtMessageSpec,
        toolChoice: ToolChoiceSpec?,
        images: Map<String, ImageInput>,
        onDone: (promptTokens: Int?, completionTokens: Int?) -> Unit,
    ): Flow<SessionOutput>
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
        options: EngineOptions,
        vision: Boolean,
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
        // The vision encoder runs on the same accelerator as the model; NPU models use the CPU for it.
        val visionBackend = if (!vision) null else when (accelerator) {
            Accelerator.GPU -> Backend.GPU()
            Accelerator.CPU, Accelerator.NPU -> Backend.CPU(threadCount = cpuThreads)
        }
        val engine = Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                visionBackend = visionBackend,
                maxNumImages = if (vision) MAX_IMAGES_PER_CONVERSATION else null,
                maxNumTokens = maxTokens,
                cacheDir = cacheDir,
                // Off means "not set" (library default), exactly as before the option existed.
                speculativeDecodingConfig = when {
                    !options.speculativeDecoding -> null
                    options.speculativeAdaptive -> SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE)
                    else -> SpeculativeDecodingConfig(SpeculativeDecodingMode.ON)
                },
            ),
        )
        // YNNPACK has no EngineConfig field, only a process-global flag that initialize() reads when it creates the native
        // engine. It is set just for this creation and restored afterwards, so a later plain load is not affected.
        // Loads never overlap: the backend runs them on its single-threaded dispatcher.
        val ynnpack = options.ynnpack && accelerator == Accelerator.CPU
        try {
            withFlagSet(YNNPACK_FLAG, ynnpack) { engine.initialize() }
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        return RealSession(engine, sessionContext(maxTokens, modelContext), contextFixed = maxTokens == null, log)
    }

    override fun hasVision(modelPath: String): Boolean = ModelInfo.from(modelPath).use { it.inputModalities().vision }

    override fun isDynamicContext(modelPath: String): Boolean =
        runCatching { ModelInfo.from(modelPath).use { it.isDynamicContext() } }.getOrDefault(false)
}

/**
 * The context size a session reports. [maxTokens] is the size the engine was created with (dynamic models only, `null`
 * for a model with a fixed size); [modelContext] is what the file states, 0 if unknown. A requested size is the size in
 * use: for a dynamic model the file states only its default (4096 for gemma-4-E2B-it), and an engine that cannot
 * provide the requested size fails to start instead (the backend then steps down).
 */
internal fun sessionContext(maxTokens: Int?, modelContext: Int): Int = maxTokens ?: modelContext

/**
 * At most this many images per request (the API's limit, history included). A kept conversation only ever continues a
 * request with the same history, so a conversation never holds more.
 */
private const val MAX_IMAGES_PER_CONVERSATION = 4

// Token counts are only available through the experimental benchmark API.
@OptIn(ExperimentalApi::class)
private class RealSession(
    private val engine: Engine,
    override val contextTokens: Int,
    override val contextFixed: Boolean,
    private val log: ServerLog,
) : LiteRtSession {
    /** Conversations not closed yet; normally at most one (the one in use or kept). */
    private val open: MutableSet<RealConversation> = Collections.synchronizedSet(LinkedHashSet())

    override fun openConversation(plan: ConversationPlan): LiteRtConversation {
        val withTools = plan.tools.isNotEmpty()
        val conversation = try {
            engine.createConversation(
                ConversationConfig(
                    systemInstruction = plan.systemInstruction?.let { Contents.of(it) },
                    initialMessages = plan.history.map { it.toLiteRt(plan.images) },
                    tools = plan.tools.map { tool(ClientTool(it, log)) },
                    samplerConfig = plan.sampler.let { SamplerConfig(it.topK, it.topP, it.temperature, it.seed) },
                    // The client executes tools; the engine must hand the calls back instead of running them.
                    automaticToolCalling = false,
                    maxOutputToken = plan.maxOutputTokens,
                    chatTemplate = plan.chatTemplate,
                ),
            )
        } catch (e: LiteRtLmJniException) {
            if (isTemplateRejectionMessage(e.message)) throw TemplateRejectedException(e.message.orEmpty(), e)
            if (withTools && isToolRejectionMessage(e.message)) throw ToolsRejectedException(e.message.orEmpty(), e)
            imageErrorOf(e.message, e)?.let { throw it }
            throw e
        }
        return RealConversation(conversation, withTools, contextTokens, onClose = { open -= it }).also { open += it }
    }

    override fun rendersTools(): Boolean = try {
        val probe = ToolSpec("pocketnode_probe", null, null)
        engine.createConversation(ConversationConfig(tools = listOf(tool(ClientTool(probe, log))), automaticToolCalling = false))
            .use { probe.name in it.renderPrefaceIntoString() }
    } catch (e: LiteRtLmJniException) {
        log.log(ServerLog.Level.WARN, "The chat template could not be checked for tool support; treating it as without", e)
        false
    }

    override fun close() {
        // The backend closes its conversations first; one left open must not outlive the engine.
        open.toList().forEach { runCatching { it.close() } }
        engine.close()
    }
}

@OptIn(ExperimentalApi::class)
private class RealConversation(
    private val conversation: Conversation,
    private val withTools: Boolean,
    private val contextTokens: Int,
    private val onClose: (RealConversation) -> Unit,
) : LiteRtConversation {
    @Volatile
    private var closed = false

    override fun tokenCount(): Int? = runCatching { conversation.getTokenCount() }.getOrNull()?.takeIf { it >= 0 }

    override fun send(
        message: LiteRtMessageSpec,
        toolChoice: ToolChoiceSpec?,
        images: Map<String, ImageInput>,
        onDone: (Int?, Int?) -> Unit,
    ): Flow<SessionOutput> = flow {
        try {
            val sent = message.toLiteRt(images)
            // Without tools the engine's default tool choice is used, exactly as before tool support.
            val messages = toolChoice?.let { conversation.sendMessageAsync(sent, toolChoice = it.toLiteRt()) }
                ?: conversation.sendMessageAsync(sent)
            // Reported once: the backend only needs to know that the reply had any.
            var channelContent = false
            messages.collect { reply ->
                if (!channelContent && reply.hasChannelContent()) {
                    channelContent = true
                    emit(SessionOutput.ChannelContent)
                }
                val text = reply.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                if (text.isNotEmpty()) emit(SessionOutput.Text(text))
                if (reply.toolCalls.isNotEmpty()) {
                    emit(SessionOutput.ToolCalls(reply.toolCalls.map { LiteRtToolCallSpec(it.name, it.arguments).toToolCall() }))
                }
            }
            // "last…" counts describe this message only: with a reused conversation the prefill is just the new message.
            val info = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            onDone(info?.lastPrefillTokenCount?.takeIf { it > 0 }, info?.lastDecodeTokenCount?.takeIf { it > 0 })
        } catch (e: CancellationException) {
            runCatching { conversation.cancelProcess() }
            throw e
        } catch (e: LiteRtLmJniException) {
            if (isTemplateRejectionMessage(e.message)) throw TemplateRejectedException(e.message.orEmpty(), e)
            // 0.20.0 reports inputs that are too long as "Input token ids are too long. Exceeding the maximum number of tokens …".
            if (e.message.orEmpty().contains("too long", ignoreCase = true)) {
                // The engine's own number can be smaller than the size it accepted at the start.
                val limit = listOfNotNull(contextTokens.takeIf { it > 0 }, engineContextLimit(e.message)).minOrNull()
                throw EngineException.ContextLengthExceeded(limit ?: contextTokens)
            }
            if (withTools && isToolRejectionMessage(e.message)) throw ToolsRejectedException(e.message.orEmpty(), e)
            imageErrorOf(e.message, e)?.let { throw it }
            throw e
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        onClose(this)
        conversation.close()
    }
}

/**
 * The engine could not apply the conversation's chat template. LiteRT-LM's Kotlin API always passes message content
 * as a list of parts; templates that concatenate `message.content` as a string fail on that (seen with
 * Qwen2.5-Coder-3B in 0.20.0: "Failed to apply template: invalid operation: tried to use + operator on unsupported
 * types string and sequence").
 */
class TemplateRejectedException(message: String, cause: Throwable) : RuntimeException(message, cause)

/** The marker of LiteRT-LM 0.20.0's template errors, at conversation creation and at send time. */
internal fun isTemplateRejectionMessage(message: String?): Boolean = message.orEmpty().contains("Failed to apply template")

private val chatMlFallback: String by lazy {
    val stream = checkNotNull(LiteRtRuntime::class.java.getResourceAsStream("/templates/chatml-fallback.jinja")) {
        "The ChatML fallback template is missing from the resources"
    }
    stream.use { it.readBytes().decodeToString() }
}

/**
 * A plain ChatML template (Qwen's format) that reads string content and lists of text parts: used instead of a model's own
 * template when the engine cannot apply that one. Loaded from the resources once.
 */
fun chatMlFallbackTemplate(): String = chatMlFallback

/**
 * A process-global, nullable LiteRT-LM switch such as `ExperimentalFlags.enableYnnpack` (`null` = library default).
 * Abstracted so the scoping in [withFlagSet] can be tested without the engine.
 */
internal class GlobalFlag(val read: () -> Boolean?, val write: (Boolean?) -> Unit)

/**
 * Runs [block] with [flag] set to `true` if [enabled], and restores the value it had before afterwards, also when
 * [block] throws. Without [enabled] the flag is not touched.
 */
internal fun <T> withFlagSet(flag: GlobalFlag, enabled: Boolean, block: () -> T): T {
    if (!enabled) return block()
    val previous = flag.read()
    flag.write(true)
    try {
        return block()
    } finally {
        flag.write(previous)
    }
}

@OptIn(ExperimentalApi::class)
private val YNNPACK_FLAG = GlobalFlag(read = { ExperimentalFlags.enableYnnpack }, write = { ExperimentalFlags.enableYnnpack = it })

/**
 * The client-facing error for a LiteRT-LM 0.20.0 error about images, `null` for anything else (strings in
 * liblitertlm_jni.so). Matched narrowly, so that unknown native errors stay internal errors:
 * - the image decoder (stb) failed: `Failed to decode image. Reason: …`, `Failed to load image data from item.`,
 *   `Image format not supported` → [EngineException.ImageUnreadable] (400 `unsupported_image`);
 * - the session has no vision executor: `Vision executor should not be null …`, `Vision executor is not available for
 *   image input…` → [EngineException.ImagesNotSupported].
 */
internal fun imageErrorOf(message: String?, cause: Throwable? = null): EngineException? {
    if (message.isNullOrEmpty()) return null
    return when {
        IMAGE_UNREADABLE.any { it in message } -> EngineException.ImageUnreadable(cause)
        "Vision executor" in message -> EngineException.ImagesNotSupported(null, cause)
        else -> null
    }
}

private val IMAGE_UNREADABLE = listOf("Failed to decode image", "Failed to load image data", "Image format not supported")

/**
 * Translates the pure message description into a LiteRT-LM message. A user message's images go first, in order, as
 * image bytes from [images] (by SHA-256), then its text; a missing image is a bug and throws.
 */
internal fun LiteRtMessageSpec.toLiteRt(images: Map<String, ImageInput> = emptyMap()): Message = when (kind) {
    LiteRtMessageSpec.Kind.USER ->
        if (imageHashes.isEmpty()) {
            Message.user(text)
        } else {
            val parts = imageHashes.map { hash ->
                Content.ImageBytes(checkNotNull(images[hash]) { "The bytes of image $hash are missing" }.bytes)
            }
            Message.user(Contents.of(if (text.isEmpty()) parts else parts + Content.Text(text)))
        }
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

/**
 * Whether a reply message carries content in a channel (0.20.0: `channels` maps a channel name to its text), e.g. the
 * reasoning of a template that thinks by default. That content is not part of the reply's text and never reaches the client.
 */
internal fun Message.hasChannelContent(): Boolean = channels.values.any { it.isNotEmpty() }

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
