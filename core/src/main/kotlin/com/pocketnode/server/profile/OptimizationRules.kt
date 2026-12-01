package com.pocketnode.server.profile

import com.pocketnode.server.engine.Accelerator
import com.pocketnode.server.hardware.recommendedThreads

/** Ein zu messender Kandidat: Beschleuniger und (für die CPU relevante) Thread-Zahl. */
data class Candidate(val accelerator: Accelerator, val cpuThreads: Int)

private const val NPU_TOLERANCE = 0.9
private const val GPU_OVER_CPU_TOLERANCE = 0.97
private const val DEFAULT_THREADS = 4
private const val MAX_THREAD_OPTION = 8

/** Typische Anfrage eines Agenten (Systemprompt, Verlauf, Tools): so viele Token rein … */
const val REFERENCE_PROMPT_TOKENS = 1500

/** … und so viele Token Antwort. */
const val REFERENCE_ANSWER_TOKENS = 300

/** Sekunden für die typische Anfrage, oder null ohne gelungene Prefill- und Decode-Messung. Für die Anzeige. */
fun typicalRequestSeconds(r: CandidateResult): Double? {
    if (r.outcome != CandidateOutcome.OK) return null
    val prefill = r.prefillTps?.takeIf { it > 0 } ?: return null
    val decode = r.decodeTps?.takeIf { it > 0 } ?: return null
    return REFERENCE_PROMPT_TOKENS / prefill + REFERENCE_ANSWER_TOKENS / decode
}

/**
 * Wählt aus den Messergebnissen eines Modells die beste Einstellung. Maßstab ist die Gesamtzeit einer
 * typischen Anfrage ([REFERENCE_PROMPT_TOKENS] lesen, [REFERENCE_ANSWER_TOKENS] schreiben). Fehlt bei einem
 * gelungenen Ergebnis die Prefill-Rate, zählt für alle nur die Schreibzeit. Die NPU gewinnt, wenn ihr Tempo
 * höchstens 10 % unter dem Schnellsten liegt; die GPU schlägt die CPU schon ab 97 % deren Tempo.
 * Ohne gelungenes Ergebnis gibt es keinen Gewinner.
 */
fun pickWinner(results: List<CandidateResult>, memoryFactor: Double): EngineChoice? {
    val ok = results.filter { it.outcome == CandidateOutcome.OK && it.decodeTps != null && it.decodeTps > 0 }
    val withPrefill = ok.all { it.prefillTps != null && it.prefillTps > 0 }
    // Tempo = 1 / Zeit der Referenzanfrage; größer ist besser.
    fun speed(r: CandidateResult): Double {
        val write = REFERENCE_ANSWER_TOKENS / r.decodeTps!!
        val read = if (withPrefill) REFERENCE_PROMPT_TOKENS / r.prefillTps!! else 0.0
        return 1.0 / (read + write)
    }
    fun best(a: Accelerator) = ok.filter { it.accelerator == a }.maxByOrNull { speed(it) }
    val cpu = best(Accelerator.CPU)
    val gpu = best(Accelerator.GPU)
    val npu = best(Accelerator.NPU)
    val top = listOfNotNull(cpu, gpu, npu).maxOfOrNull { speed(it) } ?: return null
    val threads = cpu?.cpuThreads ?: DEFAULT_THREADS
    return when {
        npu != null && speed(npu) >= NPU_TOLERANCE * top -> EngineChoice(Accelerator.NPU, threads, memoryFactor)
        gpu != null && (cpu == null || speed(gpu) >= GPU_OVER_CPU_TOLERANCE * speed(cpu)) ->
            EngineChoice(Accelerator.GPU, threads, memoryFactor)
        cpu != null -> EngineChoice(Accelerator.CPU, cpu.cpuThreads ?: DEFAULT_THREADS, memoryFactor)
        else -> null
    }
}

/**
 * Leitet die Gerätevorgabe aus den Messungen ab: Beschleuniger nach Mehrheit (bei Gleichstand gewinnt
 * die jüngste Messung), Speicheranteil als Maximum, Threads aus der jüngsten CPU-Messung.
 * Ein Modell, dessen Beschleuniger X wegen Speichermangels ausfiel und das deshalb anders gewann,
 * stimmt nicht gegen X, wenn ein anderes Modell X als Gewinner zeigt.
 */
fun deriveDefault(models: List<ModelMeasurement>): EngineChoice? {
    // Älteste zuerst; gleiche Zeitstempel behalten die Listenreihenfolge.
    val ordered = models.withIndex().sortedWith(compareBy({ it.value.measuredOn }, { it.index })).map { it.value }
    val voters = ordered.filter { it.choice != null }
    if (voters.isEmpty()) return null

    val counted = voters.filter { model ->
        val winner = model.choice!!.accelerator
        val oomOn = model.candidates.filter { it.outcome == CandidateOutcome.OUT_OF_MEMORY }.map { it.accelerator }.toSet()
        oomOn.none { x -> x != winner && voters.any { other -> other !== model && other.choice!!.accelerator == x } }
    }.ifEmpty { voters }

    val votes = counted.groupingBy { it.choice!!.accelerator }.eachCount()
    val top = votes.values.max()
    val tied = votes.filterValues { it == top }.keys
    val latestWinner = counted.last { it.choice!!.accelerator in tied }
    val accelerator = latestWinner.choice!!.accelerator

    val cpuThreads = ordered.lastOrNull { m -> m.candidates.any { it.isOkCpu() } }
        ?.candidates?.filter { it.isOkCpu() }?.maxByOrNull { it.decodeTps ?: 0.0 }?.cpuThreads
        ?: latestWinner.choice!!.cpuThreads
    val factor = voters.maxOf { it.choice!!.memoryFactor }
    return EngineChoice(accelerator, cpuThreads, factor)
}

private fun CandidateResult.isOkCpu() =
    accelerator == Accelerator.CPU && outcome == CandidateOutcome.OK && cpuThreads != null

/**
 * Speicheranteil aus dem gemessenen Zuwachs im Verhältnis zur Modellgröße, zwischen [MIN_MEMORY_FACTOR] und
 * [MAX_MEMORY_FACTOR]: Ein Profil mit größerem Faktor würde beim Einlesen verworfen.
 */
fun memoryFactor(growthBytes: Long, sizeBytes: Long): Double {
    if (sizeBytes <= 0) return MIN_MEMORY_FACTOR
    return (growthBytes.toDouble() / sizeBytes).coerceIn(MIN_MEMORY_FACTOR, MAX_MEMORY_FACTOR)
}

/**
 * Thread counts to measure, distinct and ascending, each within 1..8: the recommended count, the number of
 * cores above the slowest frequency (all cores if they are equal) and all cores (at most 8).
 */
fun cpuThreadOptions(maxFreqKhz: List<Long>): List<Int> {
    if (maxFreqKhz.isEmpty()) return listOf(1)
    val slowest = maxFreqKhz.min()
    val fast = maxFreqKhz.count { it > slowest }
    val fastOrAll = if (fast == 0) maxFreqKhz.size else fast
    return setOf(recommendedThreads(maxFreqKhz), fastOrAll, maxFreqKhz.size)
        .map { it.coerceIn(1, MAX_THREAD_OPTION) }
        .distinct()
        .sorted()
}

/** Alle zu messenden Kandidaten: je Thread-Option eine CPU, dazu GPU und NPU, falls vorhanden. */
fun candidates(gpuAvailable: Boolean, npuAvailable: Boolean, threadOptions: List<Int>): List<Candidate> {
    val threads = threadOptions.ifEmpty { listOf(1) }
    val cpu = threads.map { Candidate(Accelerator.CPU, it) }
    val gpu = if (gpuAvailable) listOf(Candidate(Accelerator.GPU, threads.max())) else emptyList()
    val npu = if (npuAvailable) listOf(Candidate(Accelerator.NPU, threads.max())) else emptyList()
    return cpu + gpu + npu
}

/** UNAVAILABLE-Einträge für Beschleuniger, die nicht gemessen werden können. */
fun unavailableResults(gpuAvailable: Boolean, npuAvailable: Boolean): List<CandidateResult> = buildList {
    if (!gpuAvailable) add(CandidateResult(Accelerator.GPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.GPU_UNAVAILABLE))
    if (!npuAvailable) add(CandidateResult(Accelerator.NPU, null, CandidateOutcome.UNAVAILABLE, error = CandidateErrors.NPU_LIBRARIES_MISSING))
}

/** Ausgang eines Optimierungsversuchs. */
enum class AttemptOutcome { CANCELLED, TOO_WARM, INTERRUPTED, ALL_FAILED, SUCCESS }

/** Letzter Versuch und wie viele es bisher waren. */
data class AttemptRecord(val outcome: AttemptOutcome, val attempts: Int)

const val MAX_AUTO_ATTEMPTS = 3

/** Ob die automatische Optimierung (noch) laufen soll: nur ohne Versuch oder nach Hitze/Unterbrechung, höchstens 3-mal. */
fun autoOptimizationDue(record: AttemptRecord?): Boolean {
    if (record == null) return true
    return when (record.outcome) {
        AttemptOutcome.TOO_WARM, AttemptOutcome.INTERRUPTED -> record.attempts < MAX_AUTO_ATTEMPTS
        else -> false
    }
}

/** Ob sich Haupt- oder Nebenversion unterscheiden. Nicht lesbare Versionen gelten als verschieden, wenn sie nicht gleich sind. */
fun litertlmVersionDiffers(measured: String, current: String): Boolean {
    fun majorMinor(v: String): Pair<Int, Int>? {
        val parts = v.trim().split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return major to minor
    }
    val a = majorMinor(measured)
    val b = majorMinor(current)
    return if (a == null || b == null) measured != current else a != b
}

/** Fügt eine Messung ein (ersetzt den Eintrag gleichen Namens und gleicher Größe) und berechnet die Vorgabe neu. */
fun withMeasurement(profile: TaskProfile?, measurement: ModelMeasurement): TaskProfile {
    val existing = profile?.models.orEmpty()
    val index = existing.indexOfFirst { it.modelName == measurement.modelName && it.sizeBytes == measurement.sizeBytes }
    val models = if (index >= 0) existing.toMutableList().also { it[index] = measurement } else existing + measurement
    return TaskProfile(deriveDefault(models), models)
}
