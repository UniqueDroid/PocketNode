package com.pocketnode.server.api

import java.util.Collections
import java.util.IdentityHashMap

/**
 * One-line description of this throwable and its causes: `"<SimpleName>: <message>"`, followed by
 * `" ← <SimpleName>: <message>"` for each cause whose message differs from every earlier one. Stops after
 * [maxDepth] throwables or when a cause was already visited.
 */
fun Throwable.causeChainText(maxDepth: Int = 8): String {
    val visited: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
    val seenMessages = mutableSetOf<String?>()
    val parts = mutableListOf<String>()
    var current: Throwable? = this
    while (current != null && parts.size < maxDepth && visited.add(current)) {
        if (seenMessages.add(current.message)) {
            val name = current::class.simpleName ?: current.javaClass.name
            parts += current.message?.let { "$name: $it" } ?: name
        }
        current = current.cause
    }
    return parts.joinToString(" ← ")
}
