package com.pocketnode.server.hardware

private const val MAX_THREADS = 4

/**
 * Recommended thread count for CPU inference from the cores' maximum frequencies (kHz).
 * Cores above the slowest group are counted so that the efficiency cores do not slow down
 * the fast ones. Result between 1 and 4.
 */
fun recommendedThreads(maxFreqKhz: List<Long>): Int {
    if (maxFreqKhz.isEmpty()) return 1
    val slowest = maxFreqKhz.min()
    val fast = maxFreqKhz.count { it > slowest }
    val count = if (fast == 0) maxFreqKhz.size else fast
    return count.coerceIn(1, MAX_THREADS)
}
