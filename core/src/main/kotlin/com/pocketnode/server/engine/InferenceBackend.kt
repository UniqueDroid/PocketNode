package com.pocketnode.server.engine

import kotlinx.coroutines.flow.Flow

interface InferenceBackend {
    val name: String
    val supported: Set<Accelerator>

    /**
     * true if the backend enforces `maxTokens` itself and reports correct token counts.
     * The EngineManager then does not truncate on its own, and `usage` is preserved.
     */
    val enforcesMaxTokens: Boolean get() = false

    /**
     * Loads the model. If [preferred] is not usable, the backend falls back and reports the real value.
     * With [strict] there is no fallback: if [preferred] cannot be used, the error is thrown.
     * [options] apply to this engine only. This is the only way to set them: a change of options always means a new
     * load (which drops a kept conversation), never a change on the loaded engine.
     */
    suspend fun load(
        model: ModelFile,
        preferred: Accelerator,
        cpuThreads: Int,
        strict: Boolean = false,
        options: EngineOptions = EngineOptions(),
    ): LoadedModel

    /** Cold flow. On success it ends with exactly one [GenerationEvent.Done]. Cancellation stops the generation. */
    fun generate(request: GenerationRequest): Flow<GenerationEvent>

    suspend fun unload()

    /**
     * What [model]'s file can do, without loading it. May read the file, so callers should not call it on a thread that
     * must not block; backends cache the answer. A load can still end up with less (see [LoadedModel.vision]).
     */
    fun capabilities(model: ModelFile): ModelCapabilities = ModelCapabilities()
}

/**
 * Optional engine features the optimizer tries on top of the winning accelerator. Both off is the plain engine,
 * exactly as before these options existed.
 */
data class EngineOptions(
    /** LiteRT-LM speculative decoding (mode ON). Needs a model with a drafter (e.g. MTP); others fail or gain nothing. */
    val speculativeDecoding: Boolean = false,
    /** LiteRT-LM's YNNPACK CPU kernels. Only affects the CPU; ignored for GPU and NPU. */
    val ynnpack: Boolean = false,
    /** Speculative decoding in mode ADAPTIVE instead of ON. Only has an effect together with [speculativeDecoding]. */
    val speculativeAdaptive: Boolean = false,
) {
    /** At least one option is on. */
    val any: Boolean get() = speculativeDecoding || ynnpack
}
