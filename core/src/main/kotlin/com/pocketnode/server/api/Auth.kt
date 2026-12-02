package com.pocketnode.server.api

import java.security.MessageDigest

/**
 * Checks an `Authorization` header against the expected API key.
 * The `Bearer` scheme is matched case-insensitively;
 * the key itself is compared exactly and in constant time.
 */
fun checkBearer(header: String?, expected: String): Boolean {
    if (header == null || expected.isEmpty()) return false
    val parts = header.trim().split(Regex("\\s+"), limit = 2)
    if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return false
    return MessageDigest.isEqual(parts[1].toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
}
