package com.pocketnode.server.engine

import com.pocketnode.server.api.toApiError

/**
 * An engine failure in a form a UI can localize: the stable API [code] says what happened, the optional
 * fields carry the values a text needs. [message] is the English message of the exception and serves as a
 * fallback for codes a UI does not know.
 */
data class EngineError(
    val code: String,
    val message: String,
    val modelId: String? = null,
    val requiredMb: Long? = null,
    val availableMb: Long? = null,
    val limitTokens: Int? = null,
    /** Message of the underlying failure (for `model_load_failed`), unchanged from the backend. */
    val causeMessage: String? = null,
)

fun EngineException.toEngineError(): EngineError {
    val api = toApiError()
    val base = EngineError(api.code, api.message ?: "")
    return when (this) {
        is EngineException.ModelNotFound -> base.copy(modelId = modelId)
        is EngineException.ModelNotLoaded -> base.copy(modelId = modelId)
        is EngineException.ModelLoadFailed ->
            base.copy(modelId = modelId, causeMessage = cause?.let { it.message ?: it::class.simpleName })
        is EngineException.InsufficientMemory -> base.copy(modelId = modelId, requiredMb = requiredMb, availableMb = availableMb)
        is EngineException.ContextLengthExceeded -> base.copy(limitTokens = limitTokens)
        else -> base
    }
}
