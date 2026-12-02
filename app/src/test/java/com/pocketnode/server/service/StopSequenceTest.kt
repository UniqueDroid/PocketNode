package com.pocketnode.server.service

import com.pocketnode.server.engine.EngineState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class StopSequenceTest {
    @Test
    fun `nothing is posted after the final notification`() = runBlocking<Unit> {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Running(8080, EngineState()))
        val events = mutableListOf<String>()
        // Collector on the single-threaded runBlocking loop: deterministic, like the service's main thread.
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            status.collect { events += "status:${notificationActions(it)}" }
        }
        runStopSequence(
            statusJob = collector,
            markNotWanted = { events += "wanted=false" },
            stopController = { events += "stop"; status.value = ServerStatus.Stopped },
            detachForeground = { events += "detach" },
            postFinal = { events += "final" },
        )
        repeat(5) { yield() }
        assertEquals(listOf("status:[STOP]", "wanted=false", "stop", "detach", "final"), events)
    }
}
