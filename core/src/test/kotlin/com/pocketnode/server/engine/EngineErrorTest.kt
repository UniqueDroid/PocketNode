package com.pocketnode.server.engine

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
