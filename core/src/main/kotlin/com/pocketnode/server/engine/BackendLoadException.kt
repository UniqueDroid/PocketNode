package com.pocketnode.server.engine

/**
 * A backend could not load a model. The message is English and meant for logs and the API; the typed fields let
 * a UI localize it. [accelerator] is the one that was asked for when [strict] (only that one was tried), otherwise
 * the last one of the fallback chain (the CPU). [cause] is the failure of the underlying runtime.
 */
class BackendLoadException(
    val modelId: String,
    val accelerator: Accelerator,
    val strict: Boolean,
    cause: Throwable?,
) : IllegalStateException(
    if (strict) "Model '$modelId' could not be loaded on $accelerator" else "Model '$modelId' could not be loaded on the CPU either",
    cause,
)
