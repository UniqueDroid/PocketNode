package com.pocketnode.server.api

import com.pocketnode.server.engine.EngineException
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerializationException

/** An error as the client sees it: HTTP status plus OpenAI error fields. */
class ApiError(
    val status: Int,
    val type: String,
    val code: String,
    message: String,
    val retryAfterSeconds: Int? = null,
    /** Only for `insufficient_memory`: the model, needed and free MB. */
    val memory: MemoryShortage? = null,
) : Exception(message) {
    fun toBody(): ErrorBody =
        ErrorBody(ErrorDetail(message ?: "", type, code, memory?.modelId, memory?.requiredMb, memory?.availableMb))

    companion object {
        fun badRequest(code: String, message: String) = ApiError(400, "invalid_request_error", code, message)
    }
}

/** The numbers of an `insufficient_memory` error. */
data class MemoryShortage(val modelId: String, val requiredMb: Long, val availableMb: Long)

private const val INVALID_REQUEST = "invalid_request_error"
private const val SERVER_ERROR = "server_error"

fun Throwable.toApiError(): ApiError = when (this) {
    is ApiError -> this
    is EngineException.QueueFull -> ApiError(429, "rate_limit_error", "queue_full", message!!, retryAfterSeconds)
    is EngineException.ModelNotFound -> ApiError(404, INVALID_REQUEST, "model_not_found", message!!)
    is EngineException.ModelNotLoaded -> ApiError(400, INVALID_REQUEST, "model_not_loaded", message!!)
    is EngineException.NoModelAvailable -> ApiError(503, SERVER_ERROR, "no_model", message!!)
    is EngineException.ModelLoadFailed -> ApiError(503, SERVER_ERROR, "model_load_failed", message!!)
    is EngineException.Unavailable -> ApiError(503, SERVER_ERROR, "unavailable", message!!, retryAfterSeconds)
    is EngineException.InsufficientMemory ->
        ApiError(503, SERVER_ERROR, "insufficient_memory", message!!, memory = MemoryShortage(modelId, requiredMb, availableMb))
    is EngineException.TooHot -> ApiError(503, SERVER_ERROR, "too_hot", message!!, retryAfterSeconds)
    is EngineException.Optimizing -> ApiError(503, SERVER_ERROR, "optimizing", message!!, retryAfterSeconds)
    is EngineException.ContextLengthExceeded -> ApiError(400, INVALID_REQUEST, "context_length_exceeded", message!!)
    is EngineException.ImagesNotSupported -> ApiError(400, INVALID_REQUEST, "images_not_supported", message!!)
    is EngineException.ImageUnreadable -> ApiError(400, INVALID_REQUEST, "unsupported_image", message!!)
    is SerializationException, is BadRequestException ->
        ApiError(400, INVALID_REQUEST, "invalid_json", "The request body is not valid JSON for this endpoint")
    // The cause goes to the log only, not to the client.
    else -> ApiError(500, SERVER_ERROR, "internal_error", "Internal error")
}
