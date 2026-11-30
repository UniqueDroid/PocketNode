package com.pocketnode.server.hardware

import com.pocketnode.server.engine.ModelFile
import kotlin.test.Test
import kotlin.test.assertEquals

class MemoryGuardTest {
    @Test
    fun `required memory adds twenty percent and headroom`() {
        val mib = 1024L * 1024
        assertEquals(1200 * mib + 512 * mib, requiredMemoryBytes(ModelFile("m", "/m", 1000 * mib)))
    }

    @Test
    fun `profile factor changes the requirement`() {
        val mib = 1024L * 1024
        assertEquals(1536 * mib + 512 * mib, requiredMemoryBytes(ModelFile("m", "/m", 1024 * mib), 1.5))
    }
}
