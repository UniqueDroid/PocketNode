package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.api.toApiError
import com.pocketnode.server.engine.EngineError
import com.pocketnode.server.engine.EngineException
import com.pocketnode.server.engine.toEngineError
import kotlin.test.Test
import kotlin.test.assertEquals

class EngineErrorTextsTest {
    private fun text(e: EngineException, loadFailureContext: Boolean = false) = engineErrorText(e.toEngineError(), loadFailureContext)

    @Test
    fun `codes without detail map to their string resource`() {
        assertEquals(ReasonText.Localized(R.string.engine_error_queue_full), text(EngineException.QueueFull(5)))
        assertEquals(ReasonText.Localized(R.string.engine_error_no_model), text(EngineException.NoModelAvailable()))
        assertEquals(ReasonText.Localized(R.string.engine_error_too_hot), text(EngineException.TooHot(30)))
        assertEquals(ReasonText.Localized(R.string.engine_error_optimizing), text(EngineException.Optimizing()))
    }

    @Test
    fun `codes with detail pass it as format arguments`() {
        assertEquals(ReasonText.Localized(R.string.engine_error_model_not_found, listOf("gemma")), text(EngineException.ModelNotFound("gemma")))
        assertEquals(ReasonText.Localized(R.string.engine_error_model_not_loaded, listOf("gemma")), text(EngineException.ModelNotLoaded("gemma")))
        assertEquals(
            ReasonText.Localized(R.string.engine_error_insufficient_memory, listOf("gemma", 2600L, 900L)),
            text(EngineException.InsufficientMemory("gemma", 2600, 900)),
        )
        assertEquals(
            ReasonText.Localized(R.string.engine_error_context_length_exceeded, listOf("4096")),
            text(EngineException.ContextLengthExceeded(4096)),
        )
    }

    @Test
    fun `load failure shows model and cause, or only the cause where the model is already named`() {
        val failure = EngineException.ModelLoadFailed("gemma", IllegalStateException("no GPU"))
        assertEquals(ReasonText.Localized(R.string.engine_error_model_load_failed_cause, listOf("gemma", "no GPU")), text(failure))
        assertEquals(ReasonText.Raw("no GPU"), text(failure, loadFailureContext = true))
    }

    @Test
    fun `unknown codes and errors missing their values fall back to the message`() {
        assertEquals(ReasonText.Raw("Busy"), text(EngineException.Unavailable("Busy", 3)))
        assertEquals(ReasonText.Raw("odd"), engineErrorText(EngineError("something_new", "odd")))
        assertEquals(ReasonText.Raw("x"), engineErrorText(EngineError("insufficient_memory", "x", modelId = "gemma")))
    }

    @Test
    fun `api responses map to the same texts as the exceptions`() {
        val exceptions = listOf(
            EngineException.QueueFull(5),
            EngineException.ModelNotFound("gemma"),
            EngineException.ModelNotLoaded("gemma"),
            EngineException.NoModelAvailable(),
            EngineException.ModelLoadFailed("gemma", IllegalStateException("x")),
            EngineException.InsufficientMemory("gemma", 2600, 900),
            EngineException.TooHot(30),
            EngineException.Optimizing(),
            EngineException.ContextLengthExceeded(4096),
        )
        for (e in exceptions) {
            val api = e.toApiError()
            val fromApi = engineErrorText(engineErrorFromApi(api.code, api.message!!))
            // The API message has no cause, so a load failure shows the model only.
            val expected = if (e is EngineException.ModelLoadFailed) {
                ReasonText.Localized(R.string.engine_error_model_load_failed, listOf("gemma"))
            } else text(e)
            assertEquals(expected, fromApi, api.code)
        }
    }

    @Test
    fun `api errors with an unparseable message or unknown code keep the message`() {
        assertEquals(ReasonText.Raw("weird"), engineErrorText(engineErrorFromApi("insufficient_memory", "weird")))
        assertEquals(ReasonText.Raw("Nope"), engineErrorText(engineErrorFromApi("invalid_api_key", "Nope")))
    }
}
