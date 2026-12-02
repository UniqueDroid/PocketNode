package com.pocketnode.server.engine

import com.pocketnode.server.api.toApiError
import com.pocketnode.server.profile.errorText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EngineErrorTest {
    @Test
    fun `insufficient memory carries model and megabytes`() {
        val exception = EngineException.InsufficientMemory("gemma", 2600, 900)
        assertEquals(
            EngineError("insufficient_memory", exception.message!!, modelId = "gemma", requiredMb = 2600, availableMb = 900),
            exception.toEngineError(),
        )
    }

    @Test
    fun `load failure carries model and cause message`() {
        val error = EngineException.ModelLoadFailed("gemma", IllegalStateException("out of luck")).toEngineError()
        assertEquals("model_load_failed", error.code)
        assertEquals("gemma", error.modelId)
        assertEquals("out of luck", error.causeMessage)
    }

    @Test
    fun `load failure without a cause message uses the cause class name`() {
        val error = EngineException.ModelLoadFailed("gemma", IllegalStateException()).toEngineError()
        assertEquals("IllegalStateException", error.causeMessage)
    }

    @Test
    fun `load failure with a backend exception carries accelerator and strictness and the root cause message`() {
        val root = IllegalStateException("GPU intentionally broken")
        val backend = BackendLoadException("gemma", Accelerator.GPU, strict = true, cause = root)
        val exception = EngineException.ModelLoadFailed("gemma", backend)
        val error = exception.toEngineError()
        assertEquals(Accelerator.GPU, error.loadAccelerator)
        assertEquals(true, error.loadStrict)
        assertEquals("GPU intentionally broken", error.causeMessage)
        // The API text stays the English message of the exception.
        assertEquals("Model 'gemma' could not be loaded", error.message)
        assertEquals("Model 'gemma' could not be loaded", exception.toApiError().message)
    }

    @Test
    fun `cause message is the deepest root beneath the backend exception`() {
        val root = IllegalStateException("real root")
        val backend = BackendLoadException("gemma", Accelerator.GPU, strict = true, cause = RuntimeException("wrapper", root))
        assertEquals("real root", EngineException.ModelLoadFailed("gemma", backend).toEngineError().causeMessage)
        val nameless = BackendLoadException("gemma", Accelerator.GPU, strict = true, cause = RuntimeException("w", IllegalStateException()))
        assertEquals("IllegalStateException", EngineException.ModelLoadFailed("gemma", nameless).toEngineError().causeMessage)
    }

    @Test
    fun `backend exception is found beneath other wrappers and without a root cause leaves the cause message empty`() {
        val backend = BackendLoadException("gemma", Accelerator.CPU, strict = false, cause = null)
        val error = EngineException.ModelLoadFailed("gemma", RuntimeException("wrapper", backend)).toEngineError()
        assertEquals(Accelerator.CPU, error.loadAccelerator)
        assertEquals(false, error.loadStrict)
        assertNull(error.causeMessage)
    }

    @Test
    fun `optimizer error text still ends in the original exception`() {
        val root = IllegalStateException("native crash at /data/x")
        val chain = BackendLoadException("gemma", Accelerator.GPU, strict = true, cause = root)
        assertEquals("IllegalStateException: native crash at …", errorText(chain))
    }

    @Test
    fun `load failure without a backend exception leaves the new fields empty`() {
        val error = EngineException.ModelLoadFailed("gemma", IllegalStateException("x")).toEngineError()
        assertNull(error.loadAccelerator)
        assertNull(error.loadStrict)
    }

    @Test
    fun `other exceptions carry their api code and message`() {
        assertEquals(EngineError("too_hot", "The device is too hot"), EngineException.TooHot(30).toEngineError())
        assertEquals(EngineError("queue_full", "The queue is full"), EngineException.QueueFull(5).toEngineError())
        assertEquals(EngineError("optimizing", EngineException.Optimizing().message!!), EngineException.Optimizing().toEngineError())
        assertEquals("gemma", EngineException.ModelNotFound("gemma").toEngineError().modelId)
        assertEquals("gemma", EngineException.ModelNotLoaded("gemma").toEngineError().modelId)
        assertEquals(4096, EngineException.ContextLengthExceeded(4096).toEngineError().limitTokens)
        assertEquals("no_model", EngineException.NoModelAvailable().toEngineError().code)
        assertEquals("unavailable", EngineException.Unavailable("Busy", 3).toEngineError().code)
        assertNull(EngineException.TooHot(30).toEngineError().modelId)
    }
}
