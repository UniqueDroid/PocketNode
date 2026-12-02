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
     */
    suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean = false): LoadedModel

    /** Cold flow. On success it ends with exactly one [GenerationEvent.Done]. Cancellation stops the generation. */
    fun generate(request: GenerationRequest): Flow<GenerationEvent>

    suspend fun unload()
}
