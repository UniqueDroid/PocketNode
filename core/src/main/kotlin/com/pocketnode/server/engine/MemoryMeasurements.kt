package com.pocketnode.server.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * What a measured memory factor applies to: one model file at one context size. A different file under the same id
 * ([sizeBytes]) or another context size ([contextTokens]) needs its own measurement.
 */
data class MeasurementKey(val modelId: String, val sizeBytes: Long, val contextTokens: Int)

/**
 * Memory factors measured on real loads of this device (memory growth / file size). The engine uses one when the
 * model has no device-profile factor, instead of the cautious default.
 */
interface MemoryMeasurements {
    /** The last factor recorded for [key], or `null`. */
    fun factorFor(key: MeasurementKey): Double?

    /** Replaces the factor for [key]. Must not block for long: the engine calls it while holding its lock. */
    fun record(key: MeasurementKey, factor: Double)
}

/** Keeps the measurements for the process lifetime only. Default for the core and tests. */
class InMemoryMeasurements : MemoryMeasurements {
    private val factors = ConcurrentHashMap<MeasurementKey, Double>()

    override fun factorFor(key: MeasurementKey): Double? = factors[key]

    override fun record(key: MeasurementKey, factor: Double) {
        factors[key] = factor
    }
}
