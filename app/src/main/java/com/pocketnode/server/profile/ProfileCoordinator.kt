package com.pocketnode.server.profile

import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.engine.EngineManager
import com.pocketnode.server.engine.ModelFile
import com.pocketnode.server.hardware.DEFAULT_MEMORY_FACTOR
import com.pocketnode.server.hardware.ThermalLevel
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
 * Zustand der Geräteprofile für Übersicht, Diagnose und `/health`.
 *
 * [source], [deviceName], [measuredOn] und [engineOutdated] beschreiben das Profil, das für dieses Gerät gilt.
 * [lastResult] ist die letzte Messung, auch eine unvollständige oder gescheiterte (für die Ergebnistabelle).
 * [lastProblem] sagt, warum die letzte Optimierung kein Profil ergab; `null` nach Erfolg.
 * Die Oberfläche übersetzt es in einen Text.
 */
data class ProfileStatus(
    val source: ProfileSource,
    val deviceName: String?,
    val measuredOn: String?,
    val optimizing: OptimizationProgress?,
    val lastResult: ModelMeasurement?,
    val engineOutdated: Boolean,
    val lastProblem: OptimizationProblem?,
)

/** Warum eine Optimierung kein Profil ergab. */
enum class OptimizationProblem {
    /** Das Gerät kühlte nicht rechtzeitig ab. */
    TOO_WARM,

    /** Kein Kandidat lieferte ein brauchbares Ergebnis. */
    ALL_FAILED,

    /** Vom Nutzer abgebrochen. */
    CANCELLED,

    /**
     * Abgebrochen, weil die App bei gestopptem Server in den Hintergrund ging: Ohne Vordergrunddienst könnte
     * Android den Prozess mitten in der Messung einfrieren. Nichts gespeichert, kein Versuch gezählt.
     */
    BACKGROUNDED,

    /** Unerwarteter Fehler, z. B. beim Speichern; Einzelheiten im Protokoll. */
    FAILED,
}

/** Wert für `profile` in `/health`. */
val ProfileSource.healthName: String
    get() = when (this) {
        ProfileSource.BUNDLED_DEVICE, ProfileSource.BUNDLED_SOC -> "bundled"
        ProfileSource.MEASURED -> "measured"
        ProfileSource.NONE -> "none"
    }

/**
 * Verbindet Profilspeicher, Profilwahl und Engine-Optimierung. Kennt keine Android-Klassen:
 * Gerätedaten und Versionen werden von außen übergeben, damit es als JVM-Test läuft.
 */
class ProfileCoordinator(
    private val store: ProfileStore,
    private val identity: DeviceIdentity,
    private val capabilities: HardwareCapabilities,
    /** Zu messende CPU-Thread-Zahlen, siehe [cpuThreadOptions]. */
    private val threadOptions: List<Int>,
    /** LiteRT-LM-Version dieser App, z. B. "0.20.0". */
    val litertlmVersion: String,
    private val ramMb: Long,
    private val androidApi: Int,
    private val appVersion: String,
    /** Heutiges Datum im ISO-Format. */
    val today: () -> String,
    private val log: ServerLog,
    /** Empfohlene Thread-Zahl, wenn GPU oder CPU von Hand gewählt sind und kein Profil Threads vorgibt. */
    private val recommendedThreads: () -> Int,
    /**
     * Wird nach jeder gespeicherten erfolgreichen Messung genau einmal aufgerufen (automatisch und von Hand)
     * und bekommt den Bibliotheksstand, mit dem gemessen wurde (Parameter `librariesFingerprint` von [optimize]).
     * Ein Fehler darin bricht die Optimierung nicht ab.
     */
    private val recordFingerprint: suspend (String) -> Unit = {},
) {
    /** Zwischengespeicherte Profile; das lokale wird nach jeder gespeicherten Messung neu gelesen. */
    private class Profiles(val local: DeviceProfile?, val bundled: List<DeviceProfile>)

    @Volatile
    private var profiles = Profiles(ownLocal(), store.bundled())

    /**
     * Die laufende Optimierung. [cancelledAs] unterscheidet den Nutzerabbruch ([OptimizationProblem.CANCELLED])
     * und den Abbruch beim Wechsel in den Hintergrund ([OptimizationProblem.BACKGROUNDED]) vom Stoppen des Servers (`null`).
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
     * Engine-Einstellung für [file]. „Automatisch“ folgt dem Profil (ohne Profil `null`, also das
     * Verhalten ohne Profile). „GPU“ und „CPU“ übersteuern nur die Recheneinheit; Threads und
     * Speicheranteil kommen weiter aus dem Profil.
     */
    fun choiceFor(file: ModelFile, preference: AcceleratorPreference): EngineChoice? {
        val choice = active(file).choice
        val accelerator = when (preference) {
            AcceleratorPreference.AUTO -> return choice
            AcceleratorPreference.GPU -> Accelerator.GPU
            AcceleratorPreference.CPU -> Accelerator.CPU
        }
        return EngineChoice(
            accelerator,
            choice?.cpuThreads ?: recommendedThreads(),
            choice?.memoryFactor ?: DEFAULT_MEMORY_FACTOR,
        )
    }

    /**
     * Nur auf Geräten ganz ohne Profil, und nur solange das Versuchsprotokoll es erlaubt.
     * Sobald eine Messung existiert, gilt deren Gerätevorgabe auch für weitere Modelle.
     */
    fun shouldAutoOptimize(file: ModelFile): Boolean =
        active(file).source == ProfileSource.NONE &&
            autoOptimizationDue(store.attempt(identity, file.fileName, file.sizeBytes))

    /** Optimierer für [engine] mit Version und Datum dieses Koordinators. */
    fun optimizer(engine: EngineManager, thermal: () -> ThermalLevel, availableMemoryBytes: () -> Long?): EngineOptimizer =
        EngineOptimizer(engine, thermal, availableMemoryBytes, litertlmVersion, today)

    /**
     * Misst [file] mit allen möglichen Kandidaten. Ein Gewinner wird im lokalen Profil gespeichert.
     *
     * Bei [automatic] wird der Versuch vorab als [AttemptOutcome.INTERRUPTED] vermerkt (zählt so bei einem
     * Prozessende) und danach mit dem echten Ausgang überschrieben. Ein Abbruch über [cancel] gilt als
     * [AttemptOutcome.CANCELLED]. Jeder andere Abbruch (Stopp oder Neustart des Servers) stellt den Eintrag
     * von vorher wieder her: Der Versuch zählt nicht, die Messung läuft beim nächsten Start erneut.
     */
    suspend fun optimize(
        optimizer: EngineOptimizer,
        file: ModelFile,
        automatic: Boolean,
        /** Fingerabdruck der NPU-Bibliotheken, die das Backend dieser Messung geladen hat (`""` = keine). */
        librariesFingerprint: String = "",
    ): OptimizationResult {
        val run = Run(currentCoroutineContext()[Job])
        check(running.compareAndSet(null, run)) { "Es läuft bereits eine Optimierung" }
        val name = file.fileName
        val before = if (automatic) store.attempt(identity, name, file.sizeBytes) else null
        val counted = (before?.attempts ?: 0) + 1
        var started = false
        fun finish(outcome: AttemptOutcome) {
            if (automatic) store.setAttempt(identity, name, file.sizeBytes, AttemptRecord(outcome, counted))
        }
        try {
            val gpu = capabilities.gpuAvailable()
            val npu = capabilities.npuAvailable()
            val candidates = candidates(gpu, npu, threadOptions)
            if (automatic) {
                store.setAttempt(identity, name, file.sizeBytes, AttemptRecord(AttemptOutcome.INTERRUPTED, counted))
                started = true
            }
            val kind = if (automatic) "Automatische Optimierung" else "Optimierung"
            log.log(ServerLog.Level.INFO, "$kind für ${file.id}: ${candidates.size} Kandidaten", null)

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
                        log.log(ServerLog.Level.WARN, "NPU-Fingerabdruck nicht gemerkt", e)
                    }
                    val choice = result.measurement.choice
                    log.log(ServerLog.Level.INFO, "Optimierung für ${file.id} fertig: ${choice?.accelerator}, ${choice?.cpuThreads} Threads", null)
                }
                is OptimizationResult.AllFailed -> {
                    finish(AttemptOutcome.ALL_FAILED)
                    publish(result.measurement, OptimizationProblem.ALL_FAILED)
                    log.log(ServerLog.Level.WARN, "Optimierung für ${file.id}: alle Kandidaten gescheitert, kein Profil gespeichert", null)
                }
                is OptimizationResult.TooWarm -> {
                    finish(AttemptOutcome.TOO_WARM)
                    val partial = ModelMeasurement(name, file.sizeBytes, today(), litertlmVersion, choice = null, candidates = result.partial)
                    publish(partial, OptimizationProblem.TOO_WARM)
                    log.log(ServerLog.Level.WARN, "Optimierung für ${file.id} abgebrochen: Gerät zu warm", null)
                }
            }
            return result
        } catch (e: CancellationException) {
            when (run.cancelledAs.get()) {
                OptimizationProblem.CANCELLED -> {
                    finish(AttemptOutcome.CANCELLED)
                    mutableStatus.update { it.copy(lastProblem = OptimizationProblem.CANCELLED) }
                    log.log(ServerLog.Level.INFO, "Optimierung für ${file.id} vom Nutzer abgebrochen", null)
                }
                OptimizationProblem.BACKGROUNDED -> {
                    // Kein Nutzerabbruch: Der Versuch zählt nicht, automatische Läufe bleiben möglich.
                    if (started) runCatching { store.setAttempt(identity, name, file.sizeBytes, before) }
                    mutableStatus.update { it.copy(lastProblem = OptimizationProblem.BACKGROUNDED) }
                    log.log(ServerLog.Level.INFO, "Optimierung für ${file.id} abgebrochen: App im Hintergrund, nichts gespeichert", null)
                }
                else -> {
                    if (started) runCatching { store.setAttempt(identity, name, file.sizeBytes, before) }
                    log.log(ServerLog.Level.INFO, "Optimierung für ${file.id} unterbrochen, läuft beim nächsten Start erneut", null)
                }
            }
            throw e
        } catch (e: Exception) {
            mutableStatus.update { it.copy(lastProblem = OptimizationProblem.FAILED) }
            throw e
        } finally {
            running.compareAndSet(run, null)
            mutableStatus.update { it.copy(optimizing = null) }
        }
    }

    /** Bricht die laufende Optimierung als Nutzerabbruch ab. Ohne laufende Optimierung ohne Wirkung. */
    fun cancel() {
        val run = running.get() ?: return
        run.cancelledAs.set(OptimizationProblem.CANCELLED)
        run.job?.cancel()
    }

    /**
     * Bricht die Messung bei gestopptem Server ab, weil die App in den Hintergrund geht: nichts speichern, keinen
     * Versuch zählen, Hinweis [OptimizationProblem.BACKGROUNDED]. Nur aufrufen, wenn eine solche Messung läuft
     * oder gerade beginnt: Hat sie sich hier noch nicht angemeldet (die Engine wird noch erzeugt), bricht der
     * Aufrufer ihren Job selbst ab, und der Hinweis wird gleich gesetzt.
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
     * Das lokale Profil, wenn es von diesem Gerät stammt. Ein fremdes (z. B. aus einer Sicherung eines anderen
     * Telefons) wird ignoriert und einmal je Lesen geloggt; die nächste eigene Messung ersetzt es.
     */
    private fun ownLocal(): DeviceProfile? {
        val local = store.local() ?: return null
        if (isOwnProfile(local.device, identity)) return local
        log.log(
            ServerLog.Level.WARN,
            "Lokales Profil eines anderen Geräts (${local.device.manufacturer} ${local.device.model}, ${local.device.socModel}) wird ignoriert",
            null,
        )
        return null
    }

    /** Profil für [file] oder, ohne Datei, die Gerätevorgabe. */
    private fun active(file: ModelFile?): ActiveChoice {
        val p = profiles
        return chooseProfile(identity, p.local, p.bundled, file?.fileName.orEmpty(), file?.sizeBytes ?: -1)
    }

    private fun publish(result: ModelMeasurement, problem: OptimizationProblem?) {
        mutableStatus.update { profileFields(it.copy(lastResult = result, lastProblem = problem)) }
    }

    /** Setzt die Felder, die vom geltenden Profil abhängen. */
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
        /** Jüngste Chat-Messung des lokalen Profils; bei gleichem Datum die zuletzt eingetragene. */
        fun latestMeasurement(local: DeviceProfile?): ModelMeasurement? =
            local?.tasks?.get(TASK_CHAT)?.models?.withIndex()
                ?.maxWithOrNull(compareBy({ it.value.measuredOn }, { it.index }))?.value
    }
}

/** Dateiname des Modells, wie er in Messungen und im Versuchsprotokoll steht (nie ein Pfad). */
private val ModelFile.fileName: String get() = File(path).name

private val DeviceIdentity.displayName: String get() = "$manufacturer $model".trim()
