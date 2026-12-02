package com.pocketnode.server.engine

sealed class EngineException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class QueueFull(val retryAfterSeconds: Int) :
        EngineException("Die Warteschlange ist voll")

    class ModelNotFound(val modelId: String) :
        EngineException("Das Modell '$modelId' ist nicht installiert")

    /** A different model was requested, but automatic switching is turned off. */
    class ModelNotLoaded(val modelId: String) :
        EngineException("Das Modell '$modelId' ist nicht geladen und der automatische Modellwechsel ist abgeschaltet")

    class NoModelAvailable :
        EngineException("Es ist kein Modell geladen und keines installiert")

    class ModelLoadFailed(val modelId: String, cause: Throwable) :
        EngineException("Das Modell '$modelId' konnte nicht geladen werden", cause)

    class Unavailable(val reason: String, val retryAfterSeconds: Int) :
        EngineException(reason)

    class InsufficientMemory(val modelId: String, val requiredMb: Long, val availableMb: Long) :
        EngineException("Zu wenig freier Speicher für '$modelId': $requiredMb MB nötig, $availableMb MB frei")

    class TooHot(val retryAfterSeconds: Int) :
        EngineException("Das Gerät ist zu heiß")

    /** The engine is currently being measured (device profile). Requests are rejected until it finishes. */
    class Optimizing(val retryAfterSeconds: Int = 30) :
        EngineException("Die Engine wird gerade für dieses Gerät optimiert")

    class ContextLengthExceeded(val limitTokens: Int) :
        EngineException("Die Eingabe ist länger als das Kontextfenster von $limitTokens Tokens")
}
