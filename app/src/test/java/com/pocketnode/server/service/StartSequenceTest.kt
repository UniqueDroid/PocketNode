package com.pocketnode.server.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class StartSequenceTest {
    private fun kotlinx.coroutines.CoroutineScope.collector(status: MutableStateFlow<ServerStatus>, posts: MutableList<String>): Job =
        launch(start = CoroutineStart.UNDISPATCHED) { status.collect { posts += "${it::class.simpleName}" } }

    @Test
    fun `last post is the real status even when start leaves it unchanged`() = runBlocking<Unit> {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.BlockedByOptimization)
        val posts = mutableListOf<String>()
        posts += "Starting"  // the provisional notification from onStartCommand
        val job = runStartSequence(
            oldStatusJob = null,
            ensureForeground = {},
            markWanted = {},
            startController = { status.value = ServerStatus.BlockedByOptimization },
            launchCollector = { collector(status, posts) },
        )
        repeat(5) { yield() }
        assertEquals(listOf("Starting", "BlockedByOptimization"), posts)
        job.cancel()
    }

    @Test
    fun `no stale status is posted before the start finishes`() = runBlocking<Unit> {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val posts = mutableListOf<String>()
        val job = runStartSequence(
            oldStatusJob = null,
            ensureForeground = { posts += "foreground" },
            markWanted = { posts += "wanted" },
            startController = { status.value = ServerStatus.Starting; posts += "started" },
            launchCollector = { collector(status, posts) },
        )
        repeat(5) { yield() }
        assertEquals(listOf("foreground", "wanted", "started", "Starting"), posts)
        job.cancel()
    }

    @Test
    fun `the old collector is replaced`() = runBlocking<Unit> {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
        val posts = mutableListOf<String>()
        val old = collector(status, posts)
        posts.clear()
        val job = runStartSequence(old, {}, {}, { status.value = ServerStatus.Starting }, { collector(status, posts) })
        repeat(5) { yield() }
        assertEquals(true, old.isCancelled)
        assertEquals(listOf("Starting"), posts)
        job.cancel()
    }
}
