package com.pocketnode.server.api

import java.security.MessageDigest

/**
 * Checks an `Authorization` header against the expected API key.
 * The `Bearer` scheme is matched case-insensitively;
 * the key itself is compared exactly and in constant time.
 */
fun checkBearer(header: String?, expected: String): Boolean {
    if (expected.isEmpty()) return false
    val token = bearerToken(header) ?: return false
    return MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
}

/** The token of a `Bearer` `Authorization` header (scheme case-insensitive, surrounding spaces ignored), else null. */
fun bearerToken(header: String?): String? {
    if (header == null) return null
    val parts = header.trim().split(Regex("\\s+"), limit = 2)
    if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
    return parts[1]
}
