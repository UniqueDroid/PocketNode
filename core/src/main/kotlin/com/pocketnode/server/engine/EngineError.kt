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
    /** For `model_load_failed` with a typed backend failure: the accelerator that failed (see [BackendLoadException]). */
    val loadAccelerator: Accelerator? = null,
    /** `true` if only [loadAccelerator] was tried, `false` if the fallback chain ended there; `null` without a typed failure. */
    val loadStrict: Boolean? = null,
)

/** Guard against cause loops and very deep chains. */
private const val MAX_CAUSE_DEPTH = 16

fun EngineException.toEngineError(): EngineError {
    val api = toApiError()
    val base = EngineError(api.code, api.message ?: "")
    return when (this) {
        is EngineException.ModelNotFound -> base.copy(modelId = modelId)
        is EngineException.ModelNotLoaded -> base.copy(modelId = modelId)
        is EngineException.ModelLoadFailed -> {
            val backend = generateSequence(cause) { it.cause }.take(MAX_CAUSE_DEPTH).filterIsInstance<BackendLoadException>().firstOrNull()
            if (backend != null) {
                // The typed failure is localized by the UI; only the runtime's own failure stays as raw detail.
                base.copy(
                    modelId = modelId,
                    causeMessage = generateSequence(backend.cause) { it.cause }.take(MAX_CAUSE_DEPTH).lastOrNull()
                        ?.let { it.message ?: it::class.simpleName },
                    loadAccelerator = backend.accelerator,
                    loadStrict = backend.strict,
                )
            } else {
                base.copy(modelId = modelId, causeMessage = cause?.let { it.message ?: it::class.simpleName })
            }
        }
        is EngineException.InsufficientMemory -> base.copy(modelId = modelId, requiredMb = requiredMb, availableMb = availableMb)
        is EngineException.ContextLengthExceeded -> base.copy(limitTokens = limitTokens)
        else -> base
    }
}
