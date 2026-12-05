package com.pocketnode.server.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class LargeBodyLimiterTest {
    private val big = MAX_BODY_BYTES + 1
    private val active = AtomicInteger()
    private val most = AtomicInteger()
    private val release = CompletableDeferred<Unit>()

    private suspend fun hold(): Int {
        most.accumulateAndGet(active.incrementAndGet(), ::maxOf)
        try {
            release.await()
        } finally {
            active.decrementAndGet()
        }
        return 1
    }

    @Test
    fun `at most two large bodies are read at the same time`() = runTest {
        val limiter = LargeBodyLimiter()
        val bodies = List(4) { async { limiter.withBody(big) { hold() } } }
        runCurrent()
        assertEquals(2, active.get())
        release.complete(Unit)
        assertEquals(List(4) { 1 }, bodies.awaitAll())
        assertEquals(2, most.get())
    }

    @Test
    fun `small bodies never wait and a body without length counts as large`() = runTest {
        val limiter = LargeBodyLimiter()
        val large = List(2) { async { limiter.withBody(big) { hold() } } }
        runCurrent()
        // Both slots taken: a body of exactly 4 MiB still goes straight through.
        assertEquals("small", limiter.withBody(MAX_BODY_BYTES) { "small" })
        val unknown = async { limiter.withBody(null) { "unknown" } }
        runCurrent()
        assertEquals(false, unknown.isCompleted)
        release.complete(Unit)
        assertEquals("unknown", unknown.await())
        large.awaitAll()
    }

    @Test
    fun `a waiting reader that goes away takes no slot`() = runTest {
        val limiter = LargeBodyLimiter()
        val large = List(2) { async { limiter.withBody(big) { hold() } } }
        runCurrent()
        val entered = AtomicInteger()
        val gone = launch { limiter.withBody(big) { entered.incrementAndGet() } }
        runCurrent()
        gone.cancel()
        release.complete(Unit)
        large.awaitAll()
        assertEquals(0, entered.get())
        // Both slots are free again.
        val next = CompletableDeferred<Unit>()
        val again = List(2) { async { limiter.withBody(big) { next.await(); 1 } } }
        runCurrent()
        assertEquals(false, again.any { it.isCompleted })
        next.complete(Unit)
        assertEquals(listOf(1, 1), again.awaitAll())
    }
}
