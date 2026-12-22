package com.pocketnode.server.profile

/**
 * Fixed benchmark prompt with about 256 input tokens. It stays unchanged so that measurements
 * from different devices and versions remain comparable. The text is intentionally German (it is
 * model input, not code documentation), so it must not be translated.
 */
val BENCHMARK_PROMPT: String = """
    Lies den folgenden Text aufmerksam und fasse ihn anschließend in drei kurzen Sätzen auf Deutsch zusammen.

    Der Leuchtturm am Roten Kliff steht seit über hundert Jahren an der Nordspitze einer kleinen Insel. Früher
    lebte dort ein Wärter mit seiner Familie, der jede Nacht die Lampe entzündete, die Linse putzte und das Wetter
    in ein dickes Buch schrieb. Bei Sturm stieg er alle zwei Stunden die einhundertzwölf Stufen hinauf, um zu
    prüfen, ob das Licht noch gleichmäßig brannte. Im Winter brachte ein Postboot einmal pro Woche Briefe, Mehl,
    Petroleum und Zeitungen, wenn die Wellen es erlaubten. Die Kinder lernten zu Hause lesen und rechnen und
    kannten jeden Vogel, der an den Felsen brütete. Später wurde die Lampe elektrisch, und eine Uhr schaltete sie
    zuverlässig ein und aus. Der Wärter zog aufs Festland, doch die Fischer erzählten noch lange von ihm. Heute
    ist der Turm ein kleines Museum. Besucher sehen dort alte Karten, das Logbuch mit seinen sorgfältigen
    Einträgen und die große Linse, die das Licht über zwanzig Seemeilen weit trug. Ein Verein pflegt das Gebäude,
    repariert das Dach nach jedem Winter und führt im Sommer Gruppen hinauf. Von oben reicht der Blick bei klarem
    Wetter bis zu den Nachbarinseln, über Sandbänke, Muschelfelder und die Fahrrinne, in der täglich Fähren,
    Frachter und Segelboote vorbeiziehen.
""".trimIndent()

/** Asks for code: repetitive output, where speculative decoding helps most. Fixed for the same reason as [BENCHMARK_PROMPT]. */
val CODE_BENCHMARK_PROMPT: String = """
    Write a Python class Stack with the methods push, pop, peek, is_empty and size. Give every method type hints and a
    short docstring, and raise IndexError with a clear message when pop or peek is called on an empty stack. Answer with
    the code only.
""".trimIndent()

/**
 * A prompt of about 1100 tokens, long enough for the engine's largest prefill step (1024 tokens), as the prompts of Open
 * WebUI are. The numbered entries keep every line different. It must not start like [BENCHMARK_PROMPT]: the engine may
 * reuse tokens a new conversation shares with the previous one.
 */
val LONG_BENCHMARK_PROMPT: String = buildString {
    appendLine("Below is the maintenance log of a small harbour. Read it and then answer the question at the end.")
    val places = listOf("north pier", "fuel station", "boat house", "main gate", "crane", "ice machine", "radio mast")
    val works = listOf("checked the cables and replaced a worn fuse", "cleaned the drain and painted the railing", "tightened the bolts and noted some rust")
    for (day in 1..LONG_PROMPT_ENTRIES) {
        appendLine("Entry $day: at the ${places[day % places.size]} the crew ${works[day % works.size]}; the work took ${day % 5 + 1} hours.")
    }
    append("Which place was visited most often? Answer in one sentence.")
}

private const val LONG_PROMPT_ENTRIES = 34
