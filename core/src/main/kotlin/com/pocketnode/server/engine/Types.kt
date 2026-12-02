package com.pocketnode.server.engine

import kotlinx.serialization.Serializable

@Serializable
enum class Accelerator { CPU, GPU, NPU }

/** Where a model file lives: the app's own model folder or a user-selected external folder. */
enum class ModelSource { APP, FOLDER }

/** An installed model file. [id] is the name under which clients address the model; [source] says where it lives. */
data class ModelFile(val id: String, val path: String, val sizeBytes: Long, val source: ModelSource = ModelSource.APP)

/** Result of a load. [accelerator] is the accelerator actually in use. */
data class LoadedModel(val id: String, val accelerator: Accelerator, val contextTokens: Int)

enum class Role { SYSTEM, USER, ASSISTANT }

data class ChatMessage(val role: Role, val text: String)

data class Sampling(val temperature: Double? = null, val topP: Double? = null, val topK: Int? = null)

data class GenerationRequest(
    val messages: List<ChatMessage>,
    val maxTokens: Int? = null,
    val sampling: Sampling = Sampling(),
    val stop: List<String> = emptyList(),
)

enum class FinishReason { STOP, LENGTH }

data class Usage(val promptTokens: Int, val completionTokens: Int)

sealed interface GenerationEvent {
    /** First event of every generation via the EngineManager: the model is loaded, tokens follow shortly. */
    data class Started(val model: LoadedModel) : GenerationEvent

    data class Token(val text: String) : GenerationEvent
    data class Done(val reason: FinishReason, val usage: Usage?) : GenerationEvent
}
