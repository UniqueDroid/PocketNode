package com.pocketnode.server.service

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineState
import com.pocketnode.server.engine.LoadedModel
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationsTest {
    private val texts = NotificationTexts(
        stopped = "Stopped",
        starting = "Starting …",
        running = { address, model, accelerator -> "Running on $address · $model · $accelerator" },
        noModel = "no model loaded",
        loading = { model -> "loading $model" },
        failed = { cause -> "Error: ${cause.logText()}" },
        blockedByOptimization = "Optimization running",
    )

    @Test
    fun `notification text for each status`() {
        assertEquals("Stopped", notificationText(ServerStatus.Stopped, null, texts))
        assertEquals("Starting …", notificationText(ServerStatus.Starting, null, texts))
        assertEquals("Error: Port 8080 is in use", notificationText(ServerStatus.Failed(FailureCause.PortInUse(8080)), null, texts))
        assertEquals("Optimization running", notificationText(ServerStatus.BlockedByOptimization, null, texts))
        val loaded = EngineState(loaded = LoadedModel("gemma", Accelerator.GPU, 4096))
        assertEquals(
            "Running on 192.168.1.5:8080 · gemma · GPU",
            notificationText(ServerStatus.Running(8080, loaded), "192.168.1.5", texts),
        )
        assertEquals(
            "Running on 192.168.1.5:8080 · no model loaded · –",
            notificationText(ServerStatus.Running(8080, EngineState()), "192.168.1.5", texts),
        )
        assertEquals(
            "Running on 192.168.1.5:8080 · loading gemma · –",
            notificationText(ServerStatus.Running(8080, EngineState(loading = "gemma")), "192.168.1.5", texts),
        )
    }

    @Test
    fun `missing address falls back to the port only`() {
        assertEquals(
            "Running on :8080 · no model loaded · –",
            notificationText(ServerStatus.Running(8080, EngineState()), null, texts),
        )
    }
}

class NotificationActionTest {
    @Test
    fun `stopped offers start only`() {
        assertEquals(listOf(NotificationAction.START), notificationActions(ServerStatus.Stopped))
    }

    @Test
    fun `failed offers retry and stop`() {
        assertEquals(
            listOf(NotificationAction.START, NotificationAction.STOP),
            notificationActions(ServerStatus.Failed(FailureCause.PortInUse(8080))),
        )
    }

    @Test
    fun `starting running and blocked offer stop only`() {
        val stopOnly = listOf(NotificationAction.STOP)
        assertEquals(stopOnly, notificationActions(ServerStatus.Starting))
        assertEquals(stopOnly, notificationActions(ServerStatus.Running(8080, EngineState())))
        assertEquals(stopOnly, notificationActions(ServerStatus.BlockedByOptimization))
    }
}
