package com.pocketnode.server.engine.litert

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GlobalFlagTest {
    /** Stands in for `ExperimentalFlags.enableYnnpack`: a process-global, nullable switch. */
    private var value: Boolean? = null
    private val writes = mutableListOf<Boolean?>()
    private val flag = GlobalFlag(read = { value }, write = { value = it; writes += it })

    @Test
    fun `ynnpack flag is set only for that engine creation and reset afterwards`() {
        val seen = withFlagSet(flag, enabled = true) { value }
        assertEquals(true, seen)
        // Back to the library default, so a later plain load is not affected.
        assertNull(value)
        assertEquals(listOf<Boolean?>(true, null), writes)
    }

    @Test
    fun `the previous value is restored, also when the engine creation fails`() {
        value = false
        assertFailsWith<IllegalStateException> { withFlagSet(flag, enabled = true) { check(value == true); error("engine failed") } }
        assertEquals(false, value)
    }

    @Test
    fun `without the option the flag is not touched`() {
        val seen = withFlagSet(flag, enabled = false) { value }
        assertNull(seen)
        assertEquals(emptyList(), writes)
    }
}
