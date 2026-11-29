package com.pocketnode.server.hardware

import com.pocketnode.server.engine.ModelFile

/** Reserve für Kontext (KV-Cache) und Laufzeit. */
const val MEMORY_HEADROOM_BYTES = 512L * 1024 * 1024

/** Speicherbedarf eines Modells: Dateigröße × 1,2 plus 512 MiB (Spec Abschnitt 8). */
fun requiredMemoryBytes(model: ModelFile): Long = model.sizeBytes * 12 / 10 + MEMORY_HEADROOM_BYTES
