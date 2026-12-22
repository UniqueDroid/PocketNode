package com.pocketnode.server.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.hardware.DEFAULT_MEMORY_FACTOR
import com.pocketnode.server.hardware.requiredMemoryBytes
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.memoryFactor
import java.util.concurrent.atomic.AtomicInteger

private const val MIB = 1024L * 1024

/** Decides before queueing whether a request is accepted (e.g. thermals in stage 3). */
fun interface AdmissionGate {
    /** `null` admits the request. */
    fun rejection(): EngineException?

    companion object {
        val Open = AdmissionGate { null }
    }
}

data class EngineConfig(
    val maxWaiting: Int = 4,
    val autoSwitch: Boolean = true,
    val preferred: Accelerator = Accelerator.GPU,
    val cpuThreads: Int = 4,
    val queueRetryAfterSeconds: Int = 5,
)

data class EngineState(
    val loaded: LoadedModel? = null,
    /** Model ID while a load is in progress. */
    val loading: String? = null,
    /** Memory estimate (bytes) of the model in [loading], set and cleared together with it. Basis of the load progress bar. */
    val loadingRequiredBytes: Long? = null,
    /** Process memory (RSS, bytes) sampled once when [loading] began, set and cleared together with it. `null` if unknown. */
    val loadStartRssBytes: Long? = null,
    val running: Boolean = false,
    val waiting: Int = 0,
    /** Last failed load, as a typed error so a UI can localize it. */
    val lastError: EngineError? = null,
    /** Tokens per second of the last completed generation, measured from the first token. */
    val lastTokensPerSecond: Double? = null,
    /** Counts finished generations. Lets observers detect activity even if they miss intermediate states. */
    val finished: Long = 0,
    /** true while [EngineManager.exclusive] is running or waiting. Requests are rejected then. */
    val optimizing: Boolean = false,
    /**
     * Accelerator the engine requested for [loaded] (profile choice, setting or default). If
     * [LoadedModel.accelerator] differs from it, the backend fell back. Only meaningful together with [loaded].
     */
    val requestedAccelerator: Accelerator? = null,
)

/**
 * The only access to the backend. Allows exactly one generation at a time,
 * queues further ones in arrival order and switches the model when needed.
 */
class EngineManager(
    private val backend: InferenceBackend,
    private val catalog: ModelCatalog,
    private val config: EngineConfig = EngineConfig(),
    private val gate: AdmissionGate = AdmissionGate.Open,
    private val nanoTime: () -> Long = System::nanoTime,
    /** Free memory in bytes; `null` turns off the check before loading. */
    private val availableMemoryBytes: () -> Long? = { null },
    /**
     * Device-profile setting for a model, including its engine options. `null` uses [EngineConfig.preferred],
     * [EngineConfig.cpuThreads], the memory factor [DEFAULT_MEMORY_FACTOR] and no engine options.
     */
    private val choiceFor: (ModelFile) -> EngineChoice? = { null },
    /**
     * Current process memory in bytes, read at load start and right after the load (a tiny read, no I/O worth a
     * thread switch); `null` if unknown.
     */
    private val processMemoryBytes: () -> Long? = { null },
    /** Memory factors measured on earlier loads; used for models without a profile factor. */
    private val measurements: MemoryMeasurements = InMemoryMeasurements(),
    /** Context size the next load asks for (the setting); `null` if unknown, then no measured factor is looked up. */
    private val contextTokens: () -> Int? = { null },
    private val log: ServerLog = ServerLog { _, _, _ -> },
) {
    private val mutableState = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = mutableState.asStateFlow()

    /** Kotlin's Mutex is fair: waiters are served in arrival order. */
    private val engineLock = Mutex()

    /** Last successfully loaded model. Target for requests without `model` when none is loaded right now. */
    @Volatile
    private var lastGoodModel: String? = null

    /** Error the currently running generation should end with. Applies to that one only. */
    @Volatile
    private var abortWith: EngineException? = null

    /** Running plus waiting generations. */
    private val admitted = AtomicInteger(0)

    /** Running plus waiting calls of [exclusive]. Determines [EngineState.optimizing]. */
    private val exclusiveCalls = AtomicInteger(0)

    /**
     * Cold flow. All checks run on collection. Throws [EngineException];
     * backend errors are passed through unchanged.
     */
    fun generate(modelId: String?, request: GenerationRequest): Flow<GenerationEvent> = flow {
        rejection()?.let { throw it }
        if (admitted.incrementAndGet() > 1 + config.maxWaiting) {
            admitted.decrementAndGet()
            throw EngineException.QueueFull(config.queueRetryAfterSeconds)
        }
        try {
            mutableState.update { it.copy(waiting = it.waiting + 1) }
            try {
                engineLock.lock()
            } finally {
                mutableState.update { it.copy(waiting = it.waiting - 1) }
            }
            // The situation may have changed while waiting, e.g. overheating or a measurement.
            rejection()?.let { engineLock.unlock(); throw it }
            try {
                abortWith = null
                mutableState.update { it.copy(running = true) }
                val hasImages = request.messages.any { it.images.isNotEmpty() }
                // Before loading: a model switch for a request the target model cannot read would be wasted.
                if (hasImages) imageRejection(modelId)?.let { throw it }
                val model = ensureLoaded(modelId)
                // The load may have ended up without vision (its vision backend failed to start).
                if (hasImages && !model.vision) throw EngineException.ImagesNotSupported(model.id)
                emit(GenerationEvent.Started(model))
                var tokens = 0
                var firstTokenAt = 0L
                backend.generate(request)
                    .withLimits(if (backend.enforcesMaxTokens) null else request.maxTokens, request.stop)
                    .catch { e ->
                        // The backend found at run time that the loaded model cannot read images after all.
                        if (e is EngineException.ImagesNotSupported && model.vision) {
                            mutableState.update { state -> state.copy(loaded = state.loaded?.takeIf { it.id == model.id }?.copy(vision = false) ?: state.loaded) }
                        }
                        // The engine takes less than it was started with: clients read the real size from now on.
                        if (e is EngineException.ContextLengthExceeded && e.limitTokens > 0) {
                            mutableState.update { state -> state.copy(loaded = state.loaded?.withContextAtMost(e.limitTokens, model.id)) }
                        }
                        throw e
                    }
                    .collect { event ->
                        abortWith?.let { throw it }
                    when (event) {
                        is GenerationEvent.Token -> if (++tokens == 1) firstTokenAt = nanoTime()
                        is GenerationEvent.Done -> recordSpeed(tokens, nanoTime() - firstTokenAt)
                        is GenerationEvent.ToolCalls -> Unit
                        is GenerationEvent.Started -> return@collect
                    }
                    emit(event)
                }
            } finally {
                abortWith = null
                mutableState.update { it.copy(running = false, finished = it.finished + 1) }
                engineLock.unlock()
            }
        } finally {
            admitted.decrementAndGet()
        }
    }

    /**
     * The rejection [generate] would give right now (measurement, [gate], full queue) without taking a place.
     * For work worth skipping when the request would be turned away anyway, such as downloading its images;
     * [generate] still checks again when the request arrives.
     */
    fun admissionCheck(): EngineException? =
        rejection() ?: EngineException.QueueFull(config.queueRetryAfterSeconds).takeIf { admitted.get() >= 1 + config.maxWaiting }

    /**
     * [EngineException.ImagesNotSupported] if the model an image request for [modelId] would run on cannot read images,
     * else `null`. The target is resolved as [generate] does (the requested id, else the loaded or last good model, else
     * the first installed one), without loading anything, so a text model is refused before downloads or a model switch.
     * An unknown or missing target gives `null`: [generate] reports it as before.
     * May read a model file (see [InferenceBackend.capabilities]); [generate] checks again under the engine lock.
     */
    fun imageRejection(modelId: String?): EngineException? {
        val target = targetId(modelId) ?: return null
        val file = catalog.find(target) ?: return null
        return EngineException.ImagesNotSupported(target).takeUnless { capabilities(file).vision }
    }

    /**
     * What [file]'s model can do. For the loaded model this is what its load achieved (vision may have failed to start);
     * for any other model what its file says.
     */
    fun capabilities(file: ModelFile): ModelCapabilities {
        val loaded = mutableState.value.loaded
        return if (loaded != null && loaded.id == file.id) ModelCapabilities(vision = loaded.vision) else backend.capabilities(file)
    }

    /** Reason to reject a request: first a running measurement, then the [gate]. */
    private fun rejection(): EngineException? =
        if (mutableState.value.optimizing) EngineException.Optimizing() else gate.rejection()

    /**
     * Gives [block] the backend to itself, e.g. for device-profile measurements.
     *
     * From the call onwards, new and already waiting requests are rejected with [EngineException.Optimizing].
     * A running generation ends normally; only then do [onStart] and then [block] start.
     * The model is unloaded before and after (also on error or cancellation); afterwards no model is loaded.
     */
    suspend fun <T> exclusive(onStart: () -> Unit = {}, block: suspend (InferenceBackend) -> T): T {
        exclusiveCalls.incrementAndGet()
        refreshOptimizing()
        try {
            engineLock.lock()
        } catch (e: Throwable) {
            exclusiveCalls.decrementAndGet()
            refreshOptimizing()
            throw e
        }
        try {
            onStart()
            if (mutableState.value.loaded != null) backend.unload()
            mutableState.update { it.copy(loaded = null) }
            return block(backend)
        } finally {
            withContext(NonCancellable) {
                // The block may have loaded models the state does not know about.
                runCatching { backend.unload() }
                mutableState.update { it.copy(loaded = null, loading = null, loadingRequiredBytes = null, loadStartRssBytes = null) }
                exclusiveCalls.decrementAndGet()
                refreshOptimizing()
                engineLock.unlock()
            }
        }
    }

    /** Reads the counter inside the update itself so concurrent calls do not write a stale value. */
    private fun refreshOptimizing() {
        mutableState.update { it.copy(optimizing = exclusiveCalls.get() > 0) }
    }

    /**
     * Ends the currently running generation with [error], e.g. on overheating.
     * Waiting requests are not affected. No effect without a running generation.
     */
    fun abortRunning(error: EngineException) {
        if (mutableState.value.running) abortWith = error
    }

    /**
     * Loads [modelId]. [skipMemoryCheck] loads even when the memory estimate says it does not fit (the user's "load
     * anyway"); the load may then fail in the backend. Requests never skip the check.
     */
    suspend fun load(modelId: String, skipMemoryCheck: Boolean = false): LoadedModel = engineLock.withLock {
        val file = catalog.find(modelId) ?: throw EngineException.ModelNotFound(modelId)
        loadLocked(file, skipMemoryCheck)
    }

    /** Unloads only if no request is running or waiting. Returns whether it unloaded. */
    suspend fun unloadIfIdle(): Boolean = engineLock.withLock {
        if (admitted.get() > 0 || mutableState.value.loaded == null) return@withLock false
        backend.unload()
        mutableState.update { it.copy(loaded = null) }
        true
    }

    suspend fun unload() = engineLock.withLock {
        backend.unload()
        mutableState.update { it.copy(loaded = null) }
    }

    private fun recordSpeed(tokens: Int, nanosSinceFirstToken: Long) {
        if (tokens < 2 || nanosSinceFirstToken <= 0) return
        val perSecond = (tokens - 1) * 1_000_000_000.0 / nanosSinceFirstToken
        mutableState.update { it.copy(lastTokensPerSecond = perSecond) }
    }

    /**
     * The model a request for [modelId] runs on: the requested id, else the loaded model, else the last good one,
     * else the first installed one; `null` if there is none.
     */
    private fun targetId(modelId: String?): String? = modelId
        ?: mutableState.value.loaded?.id
        ?: lastGoodModel?.takeIf { catalog.find(it) != null }
        ?: catalog.list().firstOrNull()?.id

    private suspend fun ensureLoaded(modelId: String?): LoadedModel {
        val loaded = mutableState.value.loaded
        val target = targetId(modelId) ?: throw EngineException.NoModelAvailable()
        if (loaded != null && loaded.id == target) return loaded
        val file = catalog.find(target) ?: throw EngineException.ModelNotFound(target)
        if (loaded != null && !config.autoSwitch) throw EngineException.ModelNotLoaded(target)
        return loadLocked(file)
    }

    /**
     * Memory requirement. The factor is the profile's measurement of this model, else the one measured on an earlier
     * load of this file at the context size the load asks for, else the profile's device default (or the factor of an
     * accelerator setting), else [DEFAULT_MEMORY_FACTOR]. A device default is not a measurement of this model, so it
     * does not hide what this model was seen to need.
     */
    private fun requiredFor(file: ModelFile, choice: EngineChoice? = choiceFor(file)): Long {
        val ownProfileFactor = choice?.takeIf { it.measuredForModel }?.memoryFactor
        val measured = { requestedContext()?.let { measurements.factorFor(MeasurementKey(file.id, file.sizeBytes, it)) } }
        return requiredMemoryBytes(file, ownProfileFactor ?: measured() ?: choice?.memoryFactor ?: DEFAULT_MEMORY_FACTOR)
    }

    private fun requestedContext(): Int? = runCatching(contextTokens).getOrNull()

    /** Memory requirement of the currently loaded model, as computed when it was loaded. Only with [engineLock] held. */
    private var loadedRequiredBytes: Long = 0L

    /** Throws [EngineException.InsufficientMemory] without unloading anything. Only with [engineLock] held. */
    private fun checkMemory(file: ModelFile, choice: EngineChoice?) {
        val free = availableMemoryBytes() ?: return
        // The loaded model is unloaded before loading, so its memory counts as free.
        // Remembered at load time: the model may have left the catalog meanwhile (folder removed or changed).
        val reclaimable = if (mutableState.value.loaded != null) loadedRequiredBytes else 0L
        val available = free + reclaimable
        val required = requiredFor(file, choice)
        if (required > available) {
            throw EngineException.InsufficientMemory(file.id, required / MIB, available / MIB)
        }
    }

    /** Call only with [engineLock] held. */
    private suspend fun loadLocked(file: ModelFile, skipMemoryCheck: Boolean = false): LoadedModel {
        val choice = choiceFor(file)
        if (!skipMemoryCheck) {
            checkMemory(file, choice)
        } else {
            try {
                checkMemory(file, choice)
            } catch (e: EngineException.InsufficientMemory) {
                log.log(
                    ServerLog.Level.WARN,
                    "Loading model '${file.id}' anyway, memory check skipped: ${e.requiredMb} MB needed, ${e.availableMb} MB free",
                    null,
                )
            }
        }
        try {
            if (mutableState.value.loaded != null) backend.unload()
            val required = requiredFor(file, choice)
            val requestedContext = requestedContext()
            val startRss = runCatching(processMemoryBytes).getOrNull()
            val freeBefore = runCatching(availableMemoryBytes).getOrNull()
            mutableState.update { it.copy(loaded = null, loading = file.id, loadingRequiredBytes = required, loadStartRssBytes = startRss) }
            val requested = choice?.accelerator ?: config.preferred
            // The profile's engine options; without a profile none. Options only ever change through a load.
            val model = backend.load(
                file,
                requested,
                choice?.cpuThreads ?: config.cpuThreads,
                options = choice?.options ?: EngineOptions(),
            )
            val measuredFactor = recordMeasurement(file, model, requestedContext, freeBefore, startRss)
            mutableState.update { it.copy(loaded = model, loading = null, loadingRequiredBytes = null, loadStartRssBytes = null, lastError = null, requestedAccelerator = requested) }
            lastGoodModel = model.id
            // What a switch can reclaim: the measured requirement of this load if there is one, else the estimate.
            loadedRequiredBytes = measuredFactor?.let { requiredMemoryBytes(file, it) } ?: required
            return model
        } catch (e: CancellationException) {
            // A cancelled load can leave a half-loaded model behind.
            withContext(NonCancellable) { runCatching { backend.unload() } }
            mutableState.update { it.copy(loaded = null, loading = null, loadingRequiredBytes = null, loadStartRssBytes = null) }
            throw e
        } catch (e: Throwable) {
            runCatching { backend.unload() }
            val error = EngineException.ModelLoadFailed(file.id, e)
            mutableState.update {
                it.copy(loaded = null, loading = null, loadingRequiredBytes = null, loadStartRssBytes = null, lastError = error.toEngineError())
            }
            throw error
        }
    }

    /**
     * Records the memory factor of a successful load. Growth is the larger of the drop in free memory and the growth
     * of the process: GPU memory does not always show in the process RSS. Nothing is recorded when neither is known.
     * The key is the context actually in use; when that differs from the requested one (a fixed model or a
     * step-down), the requested key gets the same factor, as the next load asking for it ends up the same way.
     * Returns the measured factor, or `null` without a measurement.
     */
    private fun recordMeasurement(file: ModelFile, model: LoadedModel, requestedContext: Int?, freeBefore: Long?, rssBefore: Long?): Double? {
        val freeAfter = if (freeBefore != null) runCatching(availableMemoryBytes).getOrNull() else null
        val rssAfter = if (rssBefore != null) runCatching(processMemoryBytes).getOrNull() else null
        val drop = if (freeBefore != null && freeAfter != null) freeBefore - freeAfter else null
        val growth = if (rssBefore != null && rssAfter != null) rssAfter - rssBefore else null
        val used = listOfNotNull(drop, growth).maxOrNull() ?: return null
        val factor = memoryFactor(used.coerceAtLeast(0), file.sizeBytes)
        runCatching {
            measurements.record(MeasurementKey(file.id, file.sizeBytes, model.contextTokens), factor)
            if (requestedContext != null && requestedContext != model.contextTokens) {
                measurements.record(MeasurementKey(file.id, file.sizeBytes, requestedContext), factor)
            }
        }.onFailure { log.log(ServerLog.Level.WARN, "Could not record the memory use of model '${file.id}'", it) }
        return factor
    }
}

/** The loaded model with a context of at most [limit] tokens if it is [modelId]; a larger limit changes nothing. */
private fun LoadedModel.withContextAtMost(limit: Int, modelId: String): LoadedModel =
    if (id == modelId && (contextTokens <= 0 || contextTokens > limit)) copy(contextTokens = limit) else this
