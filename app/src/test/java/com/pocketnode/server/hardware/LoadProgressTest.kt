package com.pocketnode.server.hardware

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class LoadProgressTest {
    @Test
    fun `parse VmRSS converts kB to bytes`() {
        val status = "Name:\tpocketnode\nVmPeak:\t 9000 kB\nVmRSS:\t  2048 kB\nThreads:\t12\n"
        assertEquals(2048L * 1024, parseVmRssBytes(status))
    }

    @Test
    fun `parse VmRSS returns null when missing or garbled`() {
        assertNull(parseVmRssBytes(""))
        assertNull(parseVmRssBytes("Name:\tx\nVmSize:\t5 kB\n"))
        assertNull(parseVmRssBytes("VmRSS:\tabc kB\n"))
        assertNull(parseVmRssBytes("VmRSS:\t\n"))
    }

    @Test
    fun `label bytes are capped at the requirement like the bar`() {
        assertEquals(100L, LoadProgress(500, 100).labelUsedBytes)
        assertEquals(50L, LoadProgress(50, 100).labelUsedBytes)
        assertEquals(50L, LoadProgress(50, null).labelUsedBytes)
        assertEquals(500L, LoadProgress(500, 0).labelUsedBytes)
    }

    @Test
    fun `progress fraction is capped and null without estimate`() {
        assertEquals(0.5f, LoadProgress(50, 100).fraction)
        assertEquals(1f, LoadProgress(500, 100).fraction)
        assertEquals(0f, LoadProgress(0, 100).fraction)
        assertNull(LoadProgress(50, null).fraction)
        assertNull(LoadProgress(50, 0).fraction)
        assertNull(LoadProgress(50, -5).fraction)
    }

    @Test
    fun `flow reports growth since the engine baseline every interval and null when not loading`() = runTest {
        var rss = 1_000L
        val source = MutableStateFlow<LoadStart?>(null)
        val seen = mutableListOf<LoadProgress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            loadProgressFlow(source, { rss }, 250, EmptyCoroutineContext).toList(seen)
        }
        runCurrent()
        assertEquals(listOf<LoadProgress?>(null), seen)

        source.value = LoadStart("m1", 400L, 1_000L)
        runCurrent()
        assertEquals(LoadProgress(0, 400), seen.last())
        rss = 1_100L
        advanceTimeBy(250); runCurrent()
        assertEquals(LoadProgress(100, 400), seen.last())

        // finished: bar goes away immediately, no further sampling
        source.value = null
        runCurrent()
        assertNull(seen.last())
        val count = seen.size
        rss = 5_000L
        advanceTimeBy(1_000); runCurrent()
        assertEquals(count, seen.size)

        // a new load brings its own baseline
        source.value = LoadStart("m2", 800L, 5_000L)
        runCurrent()
        assertEquals(LoadProgress(0, 800), seen.last())
    }

    @Test
    fun `a collector that starts mid load keeps the original baseline`() = runTest {
        val rss = 3_000L
        val source = MutableStateFlow<LoadStart?>(LoadStart("m1", 4_000L, 1_000L))
        val late = mutableListOf<LoadProgress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            loadProgressFlow(source, { rss }, 250, EmptyCoroutineContext).toList(late)
        }
        runCurrent()
        assertEquals(LoadProgress(2_000, 4_000), late.last())
        assertEquals(0.5f, late.last()?.fraction)
    }

    @Test
    fun `flow never reports negative use and tolerates an unreadable rss`() = runTest {
        var rss: Long? = 900L
        val source = MutableStateFlow<LoadStart?>(LoadStart("m1", null, 1_000L))
        val seen = mutableListOf<LoadProgress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            loadProgressFlow(source, { rss }, 250, EmptyCoroutineContext).toList(seen)
        }
        runCurrent()
        assertEquals(LoadProgress(0, null), seen.last())
        rss = null
        advanceTimeBy(250); runCurrent()
        assertEquals(LoadProgress(0, null), seen.last())
        source.value = LoadStart("m1", 100L, null)
        runCurrent()
        assertEquals(LoadProgress(0, 100), seen.last())
    }
}
