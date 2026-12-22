package com.pocketnode.server.profile

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.EngineOptions
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.hardware.DEFAULT_MEMORY_FACTOR
import com.pocketnode.server.hardware.HeatReading
import com.pocketnode.server.settings.AcceleratorPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * State of the device profiles for the overview, diagnosis and `/health`.
 *
 * [source], [deviceName], [measuredOn] and [engineOutdated] describe the profile that applies to this device.
 * [lastResult] is the last measurement, including an incomplete or failed one (for the result table).
 * [lastProblem] says why the last optimization yielded no profile; `null` after success.
 * The UI translates it into a text. [optimizingModel] is the id of the model being measured, `null` when none is.
 */
data class ProfileStatus(
    val source: ProfileSource,
    val deviceName: String?,
    val measuredOn: String?,
    val optimizing: OptimizationProgress?,
    val lastResult: ModelMeasurement?,
    val engineOutdated: Boolean,
    val lastProblem: OptimizationProblem?,
    val optimizingModel: String? = null,
)

/** Why an optimization yielded no profile. */
enum class OptimizationProblem {
    /** The device did not cool down in time. */
    TOO_WARM,

    /** No candidate delivered a usable result. */
    ALL_FAILED,

    /** Cancelled by the user. */
    CANCELLED,

    /**
     * Cancelled because the app went to the background while the server was stopped: without a foreground service
     * Android could freeze the process mid-measurement. Nothing saved, no attempt counted.
     */
    BACKGROUNDED,

    /** Unexpected error, e.g. while saving; details in the log. */
    FAILED,
}

/** Value for `profile` in `/health`. */
val ProfileSource.healthName: String
    get() = when (this) {
        ProfileSource.BUNDLED_DEVICE, ProfileSource.BUNDLED_SOC -> "bundled"
        ProfileSource.MEASURED -> "measured"
        ProfileSource.NONE -> "none"
    }

/**
 * Connects profile store, profile choice and engine optimization. Knows no Android classes:
 * device data and versions are passed in from outside so that it runs as a JVM test.
 */
class ProfileCoordinator(
    private val store: ProfileStore,
    private val identity: DeviceIdentity,
    private val capabilities: HardwareCapabilities,
    /** CPU thread counts to measure, see [cpuThreadOptions]. */
    private val threadOptions: List<Int>,
    /** LiteRT-LM version of this app, e.g. "0.20.0". */
    val litertlmVersion: String,
    private val ramMb: Long,
    private val androidApi: Int,
    private val appVersion: String,
    /** Today's date in ISO format. */
    val today: () -> String,
    private val log: ServerLog,
    /** Recommended thread count when GPU or CPU is chosen by hand and no profile specifies threads. */
    private val recommendedThreads: () -> Int,
    /**
     * Called exactly once after every saved successful measurement (automatic and manual)
     * and receives the library state the measurement was made with (parameter `librariesFingerprint` of [optimize]).
     * A failure in it does not abort the optimization.
     */
    private val recordFingerprint: suspend (String) -> Unit = {},
    /** Cool-down polling of the measurement; tests shorten it. */
    private val thermalPollMs: Long = 5_000,
    private val thermalMaxWaitMs: Long = 120_000,
) {
    /** Cached profiles; the local one is re-read after every saved measurement. */
    private class Profiles(val local: DeviceProfile?, val bundled: List<DeviceProfile>)

    @Volatile
    private var profiles = Profiles(ownLocal(), store.bundled())

    /**
     * The running optimization. [cancelledAs] distinguishes the user cancel ([OptimizationProblem.CANCELLED])
     * and the cancel on moving to the background ([OptimizationProblem.BACKGROUNDED]) from stopping the server (`null`).
     */
    private class Run(val job: Job?) {
        val cancelledAs = AtomicReference<OptimizationProblem?>(null)
    }

    private val running = AtomicReference<Run?>(null)

    private val mutableStatus = MutableStateFlow(
        profileFields(
            ProfileStatus(
                source = ProfileSource.NONE,
                deviceName = null,
                measuredOn = null,
                optimizing = null,
                lastResult = latestMeasurement(profiles.local),
                engineOutdated = false,
                lastProblem = null,
            ),
        ),
    )
    val status: StateFlow<ProfileStatus> = mutableStatus.asStateFlow()

    /**
     * Engine setting for [file]. "Automatic" follows the profile (without a profile `null`, i.e. the
     * behaviour without profiles). "GPU" and "CPU" only override the compute unit; threads and
     * memory share still come from the profile. The profile's engine options stay only on the accelerator
     * they were measured with, and only if they were measured with the running LiteRT-LM version: an option the new
     * library no longer supports would make every load fail, so they are dropped until the model is measured again.
     */
    fun choiceFor(file: ModelFile, preference: AcceleratorPreference): EngineChoice? {
        val choice = current(file, active(file))
        val accelerator = when (preference) {
            AcceleratorPreference.AUTO -> return choice
            AcceleratorPreference.GPU -> Accelerator.GPU
            AcceleratorPreference.CPU -> Accelerator.CPU
        }
        return EngineChoice(
            accelerator,
            choice?.cpuThreads ?: recommendedThreads(),
            choice?.memoryFactor ?: DEFAULT_MEMORY_FACTOR,
            // The model's own measured factor stays its own on another accelerator.
            measuredForModel = choice?.measuredForModel == true,
        ).withOptions(choice?.takeIf { it.accelerator == accelerator }?.options ?: EngineOptions())
    }

    /** Models whose outdated options were already reported, so the warning comes once and not on every load. */
    private val optionsDroppedFor: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The active choice, without engine options if the measurement that chose them ran on another LiteRT-LM version
     * ([litertlmVersionDiffers]). The measurement's own version counts: a later measurement of another model updates
     * the profile header but not this model's options.
     */
    private fun current(file: ModelFile, active: ActiveChoice): EngineChoice? {
        val choice = active.choice ?: return null
        if (!choice.options.any) return choice
        val measured = active.profile?.tasks?.get(TASK_CHAT)?.models
            ?.firstOrNull { it.modelName == file.fileName && it.sizeBytes == file.sizeBytes }
        val version = measured?.litertlmVersion ?: active.profile?.litertlmVersion ?: return choice
        if (!litertlmVersionDiffers(version, litertlmVersion)) return choice
        if (optionsDroppedFor.add("${file.fileName}:${file.sizeBytes}:$version")) {
            log.log(
                ServerLog.Level.WARN,
                "Engine options for ${file.id} dropped: measured with LiteRT-LM $version, running $litertlmVersion; measure again to use them",
                null,
            )
        }
        return choice.withOptions(EngineOptions())
    }

    /**
     * Only on devices without any profile, and only as long as the attempt log allows it.
     * Once a measurement exists, its device default also applies to further models.
     */
    fun shouldAutoOptimize(file: ModelFile): Boolean =
        active(file).source == ProfileSource.NONE &&
            autoOptimizationDue(store.attempt(identity, file.fileName, file.sizeBytes))

    /** Optimizer for [engine] with the version and date of this coordinator. */
    fun optimizer(engine: EngineManager, heat: () -> HeatReading, availableMemoryBytes: () -> Long?): EngineOptimizer =
        EngineOptimizer(
            engine, heat, availableMemoryBytes, litertlmVersion, today,
            thermalPollMs = thermalPollMs, thermalMaxWaitMs = thermalMaxWaitMs,
        )

    /**
     * Measures [file] with all possible candidates. A winner is saved in the local profile.
     *
     * With [automatic] the attempt is noted beforehand as [AttemptOutcome.INTERRUPTED] (so it counts on a
     * process death) and afterwards overwritten with the real outcome. A cancel via [cancel] counts as
     * [AttemptOutcome.CANCELLED]. Any other cancel (stop or restart of the server) restores the previous
     * entry: the attempt does not count, the measurement runs again at the next start.
     */
    suspend fun optimize(
        optimizer: EngineOptimizer,
        file: ModelFile,
        automatic: Boolean,
        /** Fingerprint of the NPU libraries that the backend of this measurement loaded (`""` = none). */
        librariesFingerprint: String = "",
    ): OptimizationResult {
        val run = Run(currentCoroutineContext()[Job])
        check(running.compareAndSet(null, run)) { "An optimization is already running" }
        val name = file.fileName
        val before = if (automatic) store.attempt(identity, name, file.sizeBytes) else null
        val counted = (before?.attempts ?: 0) + 1
        var started = false
        fun finish(outcome: AttemptOutcome) {
            if (automatic) store.setAttempt(identity, name, file.sizeBytes, AttemptRecord(outcome, counted))
        }
        try {
            mutableStatus.update { it.copy(optimizingModel = file.id) }
            val gpu = capabilities.gpuAvailable()
            val npu = capabilities.npuAvailable()
            val candidates = candidates(gpu, npu, threadOptions)
            if (automatic) {
                store.setAttempt(identity, name, file.sizeBytes, AttemptRecord(AttemptOutcome.INTERRUPTED, counted))
                started = true
            }
            val kind = if (automatic) "Automatic optimization" else "Optimization"
            log.log(ServerLog.Level.INFO, "$kind for ${file.id}: ${candidates.size} candidates", null)

            val result = optimizer.optimize(file, candidates, unavailableResults(gpu, npu)) { progress ->
                mutableStatus.update { it.copy(optimizing = progress) }
            }
            when (result) {
                is OptimizationResult.Done -> {
                    store.saveMeasurement(baseProfile(), result.measurement)
                    finish(AttemptOutcome.SUCCESS)
                    profiles = Profiles(ownLocal(), profiles.bundled)
                    publish(result.measurement, problem = null)
                    try {
                        recordFingerprint(librariesFingerprint)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.log(ServerLog.Level.WARN, "NPU fingerprint not recorded", e)
                    }
                    val choice = result.measurement.choice
                    val options = listOfNotNull(
                        (if (choice?.speculativeAdaptive == true) "adaptive speculative decoding" else "speculative decoding")
                            .takeIf { choice?.speculativeDecoding == true },
                        "YNNPACK".takeIf { choice?.ynnpack == true },
                    )
                    val optionsText = if (options.isEmpty()) "" else ", ${options.joinToString(", ")}"
                    log.log(ServerLog.Level.INFO, "Optimization for ${file.id} done: ${choice?.accelerator}, ${choice?.cpuThreads} threads$optionsText", null)
                    if (result.measurement.refinementSkipped) {
                        log.log(ServerLog.Level.WARN, "Optimization for ${file.id}: engine options not tried: device too warm", null)
                    }
                }
                is OptimizationResult.AllFailed -> {
                    finish(AttemptOutcome.ALL_FAILED)
                    publish(result.measurement, OptimizationProblem.ALL_FAILED)
                    log.log(ServerLog.Level.WARN, "Optimization for ${file.id}: all candidates failed, no profile saved", null)
                }
                is OptimizationResult.TooWarm -> {
                    finish(AttemptOutcome.TOO_WARM)
                    val partial = ModelMeasurement(name, file.sizeBytes, today(), litertlmVersion, choice = null, candidates = result.partial)
                    publish(partial, OptimizationProblem.TOO_WARM)
                    log.log(ServerLog.Level.WARN, "Optimization for ${file.id} cancelled: device too warm", null)
                }
            }
            return result
        } catch (e: CancellationException) {
            when (run.cancelledAs.get()) {
                OptimizationProblem.CANCELLED -> {
                    finish(AttemptOutcome.CANCELLED)
                    mutableStatus.update { it.copy(lastProblem = OptimizationProblem.CANCELLED) }
                    log.log(ServerLog.Level.INFO, "Optimization for ${file.id} cancelled by the user", null)
                }
                OptimizationProblem.BACKGROUNDED -> {
                    // Not a user cancel: the attempt does not count, automatic runs remain possible.
                    if (started) runCatching { store.setAttempt(identity, name, file.sizeBytes, before) }
                    mutableStatus.update { it.copy(lastProblem = OptimizationProblem.BACKGROUNDED) }
                    log.log(ServerLog.Level.INFO, "Optimization for ${file.id} cancelled: app in the background, nothing saved", null)
                }
                else -> {
                    if (started) runCatching { store.setAttempt(identity, name, file.sizeBytes, before) }
                    log.log(ServerLog.Level.INFO, "Optimization for ${file.id} interrupted, runs again at the next start", null)
                }
            }
            throw e
        } catch (e: Exception) {
            mutableStatus.update { it.copy(lastProblem = OptimizationProblem.FAILED) }
            throw e
        } finally {
            running.compareAndSet(run, null)
            mutableStatus.update { it.copy(optimizing = null, optimizingModel = null) }
        }
    }

    /** True when this device has its own measurement of [file] with a winner. */
    fun measured(file: ModelFile): Boolean =
        profiles.local?.tasks?.get(TASK_CHAT)?.models
            ?.any { it.modelName == file.fileName && it.sizeBytes == file.sizeBytes && it.choice != null } == true

    /** Cancels the running optimization as a user cancel. No effect without a running optimization. */
    fun cancel() {
        val run = running.get() ?: return
        run.cancelledAs.set(OptimizationProblem.CANCELLED)
        run.job?.cancel()
    }

    /**
     * Cancels the measurement with the server stopped because the app goes to the background: save nothing, count no
     * attempt, hint [OptimizationProblem.BACKGROUNDED]. Only call if such a measurement is running
     * or is just starting: if it has not registered here yet (the engine is still being created), the
     * caller cancels its job itself, and the hint is set right away.
     */
    fun cancelForBackground() {
        val run = running.get()
        if (run == null) {
            mutableStatus.update { it.copy(lastProblem = OptimizationProblem.BACKGROUNDED) }
            return
        }
        run.cancelledAs.compareAndSet(null, OptimizationProblem.BACKGROUNDED)
        run.job?.cancel()
    }

    /**
     * The local profile, if it comes from this device. A foreign one (e.g. from a backup of another
     * phone) is ignored and logged once per read; the next own measurement replaces it.
     */
    private fun ownLocal(): DeviceProfile? {
        val local = store.local() ?: return null
        if (isOwnProfile(local.device, identity)) return local
        log.log(
            ServerLog.Level.WARN,
            "Local profile of another device (${local.device.manufacturer} ${local.device.model}, ${local.device.socModel}) is ignored",
            null,
        )
        return null
    }

    /** Profile for [file] or, without a file, the device default. */
    private fun active(file: ModelFile?): ActiveChoice {
        val p = profiles
        return chooseProfile(identity, p.local, p.bundled, file?.fileName.orEmpty(), file?.sizeBytes ?: -1)
    }

    private fun publish(result: ModelMeasurement, problem: OptimizationProblem?) {
        mutableStatus.update { profileFields(it.copy(lastResult = result, lastProblem = problem)) }
    }

    /** Sets the fields that depend on the applicable profile. */
    private fun profileFields(status: ProfileStatus): ProfileStatus {
        val active = active(null)
        val profile = active.profile
        val deviceName = when (active.source) {
            ProfileSource.MEASURED -> identity.displayName
            ProfileSource.BUNDLED_DEVICE, ProfileSource.BUNDLED_SOC -> profile?.device?.displayName
            ProfileSource.NONE -> null
        }
        return status.copy(
            source = active.source,
            deviceName = deviceName,
            measuredOn = profile?.measuredOn,
            engineOutdated = profile != null && litertlmVersionDiffers(profile.litertlmVersion, litertlmVersion),
        )
    }

    private fun baseProfile() = DeviceProfile(
        schemaVersion = PROFILE_SCHEMA_VERSION,
        device = identity,
        ramMb = ramMb,
        androidApi = androidApi,
        appVersion = appVersion,
        litertlmVersion = litertlmVersion,
        measuredOn = today(),
        tasks = emptyMap(),
    )

    private companion object {
        /** Most recent chat measurement of the local profile; with the same date, the one entered last. */
        fun latestMeasurement(local: DeviceProfile?): ModelMeasurement? =
            local?.tasks?.get(TASK_CHAT)?.models?.withIndex()
                ?.maxWithOrNull(compareBy({ it.value.measuredOn }, { it.index }))?.value
    }
}

/** File name of the model as it appears in measurements and in the attempt log (never a path). */
private val ModelFile.fileName: String get() = File(path).name

private val DeviceIdentity.displayName: String get() = "$manufacturer $model".trim()
