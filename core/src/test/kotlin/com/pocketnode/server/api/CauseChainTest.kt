package com.pocketnode.server.api

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.BackendLoadException
import com.pocketnode.server.engine.EngineException
import kotlin.test.Test
import kotlin.test.assertEquals

class CauseChainTest {
    private class Looping(message: String) : RuntimeException(message)

    @Test
    fun outerOnly() {
        assertEquals("IllegalStateException: boom", IllegalStateException("boom").causeChainText())
    }

    @Test
    fun chainListsEachDistinctMessage() {
        val root = RuntimeException("Failed to create engine: x")
        val backend = BackendLoadException("gemma", Accelerator.CPU, false, root)
        val outer = EngineException.ModelLoadFailed("gemma", backend)
        assertEquals(
            listOf(
                "ModelLoadFailed: Model 'gemma' could not be loaded",
                "BackendLoadException: ${backend.message}",
                "RuntimeException: Failed to create engine: x",
            ).joinToString(" ← "),
            outer.causeChainText(),
        )
    }

    @Test
    fun duplicateMessagesAppearOnce() {
        val outer = RuntimeException("same", IllegalStateException("same", IllegalArgumentException("other")))
        assertEquals("RuntimeException: same ← IllegalArgumentException: other", outer.causeChainText())
    }

    @Test
    fun cycleStops() {
        val a = Looping("a")
        val b = Looping("b")
        a.initCause(b)
        b.initCause(a)
        assertEquals("Looping: a ← Looping: b", a.causeChainText())
    }

    @Test
    fun depthIsLimited() {
        val chain = (1..5).fold<Int, Throwable?>(null) { cause, i -> RuntimeException("m$i", cause) }!!
        assertEquals("RuntimeException: m5 ← RuntimeException: m4", chain.causeChainText(maxDepth = 2))
    }
}
