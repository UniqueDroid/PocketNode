package com.pocketnode.server.engine

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import kotlin.random.Random

@Serializable
enum class Accelerator { CPU, GPU, NPU }

/** Where a model file lives: the app's own model folder or a user-selected external folder. */
enum class ModelSource { APP, FOLDER }

/** An installed model file. [id] is the name under which clients address the model; [source] says where it lives. */
data class ModelFile(val id: String, val path: String, val sizeBytes: Long, val source: ModelSource = ModelSource.APP)

/**
 * Result of a load. [accelerator] is the accelerator actually in use. [vision]: the model reads images with this load
 * (false for a model without a vision encoder, and for one whose vision backend failed to start).
 * [contextTokens] is the context size in use (after any step-down). [contextFixed]: the model file fixes that size, the
 * context setting does not apply to it.
 */
data class LoadedModel(
    val id: String,
    val accelerator: Accelerator,
    val contextTokens: Int,
    val vision: Boolean = false,
    val contextFixed: Boolean = false,
)

/** What a model file can do beyond text. [vision]: it has a vision encoder and can read images. */
data class ModelCapabilities(val vision: Boolean = false)

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

/** A function call requested by the model. [argumentsJson] is always a JSON string (an object for well-formed calls). */
data class ToolCall(val id: String, val name: String, val argumentsJson: String)

/**
 * An image as the engine gets it: its bytes, their SHA-256 (lowercase hex) and the MIME type from the magic bytes.
 * Two images are equal when their hashes are, so messages compare by image content without comparing bytes.
 */
class ImageInput(val bytes: ByteArray, val sha256: String, val mime: String) {
    override fun equals(other: Any?): Boolean = other is ImageInput && sha256 == other.sha256

    override fun hashCode(): Int = sha256.hashCode()

    override fun toString(): String = "ImageInput($mime, ${bytes.size} bytes, sha256=$sha256)"

    companion object {
        fun of(bytes: ByteArray, mime: String): ImageInput {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return ImageInput(bytes, digest.joinToString("") { "%02x".format(it) }, mime)
        }
    }
}

/**
 * One chat message. [toolCalls] is only set on assistant messages that request tool calls.
 * [toolCallId] and [toolName] are only set on [Role.TOOL] messages (the result of that call).
 * [images] are only set on [Role.USER] messages, in the client's order; they go before [text].
 */
data class ChatMessage(
    val role: Role,
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val images: List<ImageInput> = emptyList(),
)

/** A function the client offers to the model. [parametersJson] is the JSON schema object as a string. */
data class ToolSpec(val name: String, val description: String?, val parametersJson: String?)

sealed interface ToolChoiceSpec {
    data object Auto : ToolChoiceSpec
    data object None : ToolChoiceSpec
    data object Required : ToolChoiceSpec
    data class Function(val name: String) : ToolChoiceSpec
}

data class Sampling(val temperature: Double? = null, val topP: Double? = null, val topK: Int? = null)

data class GenerationRequest(
    val messages: List<ChatMessage>,
    val maxTokens: Int? = null,
    val sampling: Sampling = Sampling(),
    val stop: List<String> = emptyList(),
    val tools: List<ToolSpec> = emptyList(),
    val toolChoice: ToolChoiceSpec = ToolChoiceSpec.Auto,
)

enum class FinishReason { STOP, LENGTH, TOOL_CALLS }

/**
 * Token counts of one generation. [promptTokens] is the whole prompt; [reusedTokens] of it came from a kept
 * conversation and were not read again. Only prompt and completion tokens go out on the wire.
 */
data class Usage(val promptTokens: Int, val completionTokens: Int, val reusedTokens: Int = 0)

sealed interface GenerationEvent {
    /** First event of every generation via the EngineManager: the model is loaded, tokens follow shortly. */
    data class Started(val model: LoadedModel) : GenerationEvent

    data class Token(val text: String) : GenerationEvent

    /** The model asks for function calls. Emitted before [Done], which then carries [FinishReason.TOOL_CALLS]. */
    data class ToolCalls(val calls: List<ToolCall>) : GenerationEvent

    data class Done(val reason: FinishReason, val usage: Usage?) : GenerationEvent
}

private const val TOOL_CALL_ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
private const val TOOL_CALL_ID_LENGTH = 24

/** `call_` followed by 24 random characters from `[A-Za-z0-9]`. */
fun newToolCallId(random: Random = Random.Default): String =
    "call_" + String(CharArray(TOOL_CALL_ID_LENGTH) { TOOL_CALL_ID_ALPHABET[random.nextInt(TOOL_CALL_ID_ALPHABET.length)] })
