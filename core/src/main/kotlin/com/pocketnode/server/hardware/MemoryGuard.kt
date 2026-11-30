package com.pocketnode.server.hardware

import com.pocketnode.server.engine.ModelFile
import kotlin.math.roundToLong

/** Reserve für Kontext (KV-Cache) und Laufzeit. */
const val MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024

/** Speicherfaktor ohne Geräteprofil: Dateigröße × 1,2. */
const val DEFAULT_MEMORY_FACTOR = 1.2

/**
 * Speicherbedarf eines Modells: Dateigröße × [factor] plus 512 MiB (Spec Abschnitt 8).
 * Ohne Profil gilt [DEFAULT_MEMORY_FACTOR], mit Profil der gemessene Faktor.
 */
fun requiredMemoryBytes(model: ModelFile, factor: Double = DEFAULT_MEMORY_FACTOR): Long =
    (model.sizeBytes * factor).roundToLong() + MEMORY_HEADROOM_BYTES
