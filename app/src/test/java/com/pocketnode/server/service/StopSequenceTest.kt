package com.pocketnode.server.service

import com.pocketnode.server.engine.EngineState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class StopSequenceTest {
    @Test
    fun `nothing is posted after the final notification`() = runBlocking<Unit> {
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Running(8080, EngineState()))
        val posts = java.util.Collections.synchronizedList(mutableListOf<String>())
        // Like the service: the collector posts every status it sees.
        val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            status.collect { posts += "status:${notificationAction(it)}" }
        }
        runStopSequence(
            statusJob = collector,
            markNotWanted = { posts += "wanted=false" },
            stopController = { status.value = ServerStatus.Stopped },
            detachForeground = { posts += "detach" },
            postFinal = { posts += "final" },
        )
        kotlinx.coroutines.delay(100)
        assertEquals(listOf("status:STOP", "wanted=false", "detach", "final"), posts.toList())
    }
}
