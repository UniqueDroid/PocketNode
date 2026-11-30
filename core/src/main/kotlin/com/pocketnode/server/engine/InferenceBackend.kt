package com.pocketnode.server.engine

import kotlinx.coroutines.flow.Flow

interface InferenceBackend {
    val name: String
    val supported: Set<Accelerator>

    /**
     * true, wenn das Backend `maxTokens` selbst durchsetzt und dabei korrekte Token-Zahlen liefert.
     * Dann kürzt der EngineManager nicht selbst, und `usage` bleibt erhalten.
     */
    val enforcesMaxTokens: Boolean get() = false

    /**
     * Lädt das Modell. Ist [preferred] nicht nutzbar, fällt das Backend zurück und meldet den echten Wert.
     * Mit [strict] gibt es keinen Rückfall: Lässt sich [preferred] nicht nutzen, wird der Fehler geworfen.
     */
    suspend fun load(model: ModelFile, preferred: Accelerator, cpuThreads: Int, strict: Boolean = false): LoadedModel

    /** Kalter Flow. Endet bei Erfolg mit genau einem [GenerationEvent.Done]. Abbruch stoppt die Generierung. */
    fun generate(request: GenerationRequest): Flow<GenerationEvent>

    suspend fun unload()
}
