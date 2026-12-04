package com.pocketnode.server.api

/** The token of a `Bearer` `Authorization` header (scheme case-insensitive, surrounding spaces ignored), else null. */
fun bearerToken(header: String?): String? {
    if (header == null) return null
    val parts = header.trim().split(Regex("\\s+"), limit = 2)
    if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
    return parts[1]
}
