package com.pocketnode.server.engine

sealed class EngineException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class QueueFull(val retryAfterSeconds: Int) :
        EngineException("The queue is full")

    class ModelNotFound(val modelId: String) :
        EngineException("Model '$modelId' is not installed")

    /** A different model was requested, but automatic switching is turned off. */
    class ModelNotLoaded(val modelId: String) :
        EngineException("Model '$modelId' is not loaded and automatic model switching is turned off")

    class NoModelAvailable :
        EngineException("No model is loaded and none is installed")

    class ModelLoadFailed(val modelId: String, cause: Throwable) :
        EngineException("Model '$modelId' could not be loaded", cause)

    class Unavailable(val reason: String, val retryAfterSeconds: Int) :
        EngineException(reason)

    class InsufficientMemory(val modelId: String, val requiredMb: Long, val availableMb: Long) :
        EngineException("Not enough free memory for '$modelId': $requiredMb MB needed, $availableMb MB free")

    class TooHot(val retryAfterSeconds: Int) :
        EngineException("The device is too hot")

    /** The engine is currently being measured (device profile). Requests are rejected until it finishes. */
    class Optimizing(val retryAfterSeconds: Int = 30) :
        EngineException("The engine is currently being optimized for this device")

    class ContextLengthExceeded(val limitTokens: Int) :
        EngineException("The input is longer than the context window of $limitTokens tokens")

    /** The request has images, but the model (or this backend) cannot read them. */
    class ImagesNotSupported(val modelId: String?, cause: Throwable? = null) :
        EngineException("This model cannot read images", cause)

    /** The engine could not decode an image although its magic bytes looked right (damaged or unusual file). */
    class ImageUnreadable(cause: Throwable? = null) :
        EngineException("An image could not be read: it is damaged or in a form the model cannot decode", cause)
}
