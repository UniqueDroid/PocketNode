package com.pocketnode.server.hardware

import com.pocketnode.server.engine.ModelFile
import kotlin.math.roundToLong

/** Reserve for context (KV cache) and runtime. */
const val MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024

/** Memory factor without a device profile: file size × 1.2. */
const val DEFAULT_MEMORY_FACTOR = 1.2

/**
 * Memory requirement of a model: file size × [factor] plus 512 MiB (spec section 8).
 * Without a profile [DEFAULT_MEMORY_FACTOR] applies, with a profile the measured factor.
 */
fun requiredMemoryBytes(model: ModelFile, factor: Double = DEFAULT_MEMORY_FACTOR): Long =
    (model.sizeBytes * factor).roundToLong() + MEMORY_HEADROOM_BYTES
