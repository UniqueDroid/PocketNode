package com.pocketnode.server.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemoryMeasurementsTest {
    private val key = MeasurementKey("qwen", 6_000_000_000, 16384)

    @Test
    fun `an unknown key has no factor`() {
        assertNull(InMemoryMeasurements().factorFor(key))
    }

    @Test
    fun `a recorded factor is returned for the same key only`() {
        val measurements = InMemoryMeasurements()
        measurements.record(key, 1.3)
        assertEquals(1.3, measurements.factorFor(key))
        assertNull(measurements.factorFor(key.copy(contextTokens = 65536)))
        assertNull(measurements.factorFor(key.copy(sizeBytes = 6_000_000_001)))
        assertNull(measurements.factorFor(key.copy(modelId = "other")))
    }

    @Test
    fun `a new record replaces the old one`() {
        val measurements = InMemoryMeasurements()
        measurements.record(key, 1.3)
        measurements.record(key, 1.1)
        assertEquals(1.1, measurements.factorFor(key))
    }
}
