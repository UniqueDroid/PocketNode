package com.pocketnode.server.engine

/** The context sizes (tokens) the setting offers, smallest first. */
val CONTEXT_SIZES = listOf(4096, 8192, 16384, 32768, 65536, 131072)

/** Context size for models with a dynamic context when nothing else is set. */
const val DEFAULT_CONTEXT_TOKENS = 16384

/** The next smaller entry of [CONTEXT_SIZES] below [size]; `null` when there is none (at or below 4096). */
fun stepDown(size: Int): Int? = CONTEXT_SIZES.lastOrNull { it < size }
