package com.pocketnode.server.engine.litert

import java.io.File

/** Whether the model file is a Qwen3.5 (files are named like `Qwen3.5-2B_int8_….litertlm`). */
fun isQwen35(path: String): Boolean = File(path).name.startsWith("Qwen3.5", ignoreCase = true)

/** The size of the attention cache built into the Qwen3.5 files. */
private const val QWEN35_CONTEXT_TOKENS = 4096

/**
 * The most tokens the model file can hold although it claims a dynamic context, `null` if nothing is known. The Qwen3.5
 * files start with any requested size but fail on input beyond 4096 tokens.
 */
fun knownContextLimit(path: String): Int? = QWEN35_CONTEXT_TOKENS.takeIf { isQwen35(path) }

private val EXCEEDED_TOKENS = Regex("""(\d+)\s*>=\s*(\d+)""")

/** The limit in an engine error such as "… maximum number of tokens allowed: 5226 >= 4096", `null` without one. */
internal fun engineContextLimit(message: String?): Int? =
    EXCEEDED_TOKENS.find(message.orEmpty())?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it > 0 }
