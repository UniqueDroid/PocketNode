package com.pocketnode.server.service

import com.pocketnode.server.settings.Settings
import kotlin.test.Test
import kotlin.test.assertEquals

class BootDecisionTest {
    @Test
    fun `boot starts only with autostart and server wanted`() {
        val base = Settings(apiKey = "k")
        for (autostart in listOf(false, true)) for (wanted in listOf(false, true)) {
            assertEquals(
                autostart && wanted,
                shouldStartOnBoot(base.copy(autostart = autostart, serverWanted = wanted)),
                "autostart=$autostart serverWanted=$wanted",
            )
        }
    }
}
