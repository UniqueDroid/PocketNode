package com.pocketnode.server.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.pocketnode.server.R
import com.pocketnode.server.engine.EngineError

/**
 * Pure mapping from an engine error to its localized text, chosen by the stable error code. Codes the UI does
 * not know, and errors missing the values their text needs, fall back to the English message unchanged.
 *
 * @param loadFailureContext `true` where the text follows "<model> could not be loaded:" already, so a
 * `model_load_failed` error shows only its cause.
 */
fun engineErrorText(error: EngineError, loadFailureContext: Boolean = false): ReasonText {
    val fallback = ReasonText.Raw(error.message)
    val id = error.modelId
    return when (error.code) {
        "queue_full" -> ReasonText.Localized(R.string.engine_error_queue_full)
        "no_model" -> ReasonText.Localized(R.string.engine_error_no_model)
        "too_hot" -> ReasonText.Localized(R.string.engine_error_too_hot)
        "optimizing" -> ReasonText.Localized(R.string.engine_error_optimizing)
        "model_not_found" -> id?.let { ReasonText.Localized(R.string.engine_error_model_not_found, listOf(it)) } ?: fallback
        "model_not_loaded" -> id?.let { ReasonText.Localized(R.string.engine_error_model_not_loaded, listOf(it)) } ?: fallback
        "model_load_failed" -> when {
            id == null -> fallback
            error.causeMessage == null -> ReasonText.Localized(R.string.engine_error_model_load_failed, listOf(id))
            loadFailureContext -> ReasonText.Raw(error.causeMessage!!)
            else -> ReasonText.Localized(R.string.engine_error_model_load_failed_cause, listOf(id, error.causeMessage!!))
        }
        "insufficient_memory" -> {
            val required = error.requiredMb
            val available = error.availableMb
            if (id != null && required != null && available != null) {
                ReasonText.Localized(R.string.engine_error_insufficient_memory, listOf(id, required, available))
            } else fallback
        }
        "context_length_exceeded" ->
            error.limitTokens?.let { ReasonText.Localized(R.string.engine_error_context_length_exceeded, listOf(it.toString())) } ?: fallback
        else -> fallback
    }
}

private val NOT_INSTALLED = Regex("^Model '(.+)' is not installed$")
private val NOT_LOADED = Regex("^Model '(.+)' is not loaded and ")
private val LOAD_FAILED = Regex("^Model '(.+)' could not be loaded$")
private val NO_MEMORY = Regex("^Not enough free memory for '(.+)': (\\d+) MB needed, (\\d+) MB free$")
private val CONTEXT = Regex("window of (\\d+) tokens$")

/**
 * Rebuilds an [EngineError] from the code and message of an API error response (the test chat only sees the
 * HTTP body). The values a text needs are read from the message; if that fails the error keeps only code and
 * message and [engineErrorText] shows the message.
 */
fun engineErrorFromApi(code: String, message: String): EngineError {
    val base = EngineError(code, message)
    return when (code) {
        "model_not_found" -> NOT_INSTALLED.find(message)?.let { base.copy(modelId = it.groupValues[1]) }
        "model_not_loaded" -> NOT_LOADED.find(message)?.let { base.copy(modelId = it.groupValues[1]) }
        "model_load_failed" -> LOAD_FAILED.find(message)?.let { base.copy(modelId = it.groupValues[1]) }
        "insufficient_memory" -> NO_MEMORY.find(message)?.let {
            base.copy(modelId = it.groupValues[1], requiredMb = it.groupValues[2].toLong(), availableMb = it.groupValues[3].toLong())
        }
        "context_length_exceeded" -> CONTEXT.find(message)?.let { base.copy(limitTokens = it.groupValues[1].toInt()) }
        else -> null
    } ?: base
}

@Composable
fun engineErrorString(error: EngineError, loadFailureContext: Boolean = false): String =
    when (val text = engineErrorText(error, loadFailureContext)) {
        is ReasonText.Localized -> stringResource(text.text, *text.args.toTypedArray())
        is ReasonText.Raw -> text.text
    }
