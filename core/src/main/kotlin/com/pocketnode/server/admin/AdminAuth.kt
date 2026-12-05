package com.pocketnode.server.admin

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** PBKDF2-HMAC-SHA256 password hashing. Encoded as `pbkdf2-sha256$<iterations>$<saltB64>$<hashB64>`. */
object PasswordHasher {
    const val MIN_LENGTH = 8
    private const val ALGORITHM = "pbkdf2-sha256"
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256
    private val random = SecureRandom()

    /** @throws IllegalArgumentException when [password] has fewer than [MIN_LENGTH] characters. */
    fun hash(password: String, iterations: Int = 150_000): String {
        require(password.length >= MIN_LENGTH) { "Password must have at least $MIN_LENGTH characters" }
        require(iterations > 0) { "Iterations must be positive" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val enc = Base64.getEncoder()
        return "$ALGORITHM\$$iterations\$${enc.encodeToString(salt)}\$${enc.encodeToString(derive(password, salt, iterations))}"
    }

    /** True when [password] matches [encoded]. Never throws; a malformed [encoded] never matches. */
    fun verify(password: String, encoded: String): Boolean {
        return try {
            val parts = encoded.split('$')
            if (parts.size != 4 || parts[0] != ALGORITHM) return false
            val iterations = parts[1].toInt()
            if (iterations <= 0) return false
            val salt = Base64.getDecoder().decode(parts[2])
            val expected = Base64.getDecoder().decode(parts[3])
            if (salt.isEmpty() || expected.isEmpty()) return false
            val actual = derive(password, salt, iterations, expected.size * 8)
            MessageDigest.isEqual(actual, expected)
        } catch (_: Exception) {
            false
        }
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int, bits: Int = KEY_BITS): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, bits)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

/**
 * In-memory admin sessions. A token is valid for [idleMs] after its last use and [absoluteMs] after creation,
 * whichever ends first, and only while the admin password is still the one it was created under: a sign-in that
 * verified the old password while the password changed cannot outlive the change. Thread-safe.
 */
class SessionStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleMs: Long = 12 * 3_600_000L,
    private val absoluteMs: Long = 7 * 86_400_000L,
) {
    private class Session(val passwordHash: String, val createdAt: Long, var lastUsedAt: Long)

    private val random = SecureRandom()
    private val sessions = HashMap<String, Session>()

    /**
     * A new session under [passwordHash], the encoded password the sign-in was verified against; returns its token
     * (32 random bytes, URL-safe Base64 without padding).
     */
    @Synchronized
    fun create(passwordHash: String): String {
        val now = clock()
        purge(now)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        sessions[token] = Session(passwordHash, now, now)
        return token
    }

    /**
     * True for a live session created under [currentHash], the encoded password stored now (null: none is set);
     * also counts as use and restarts its idle time. A session that fails the check is removed.
     */
    @Synchronized
    fun valid(token: String?, currentHash: String?): Boolean {
        if (token == null) return false
        val session = sessions[token] ?: return false
        val now = clock()
        if (currentHash == null || session.passwordHash != currentHash ||
            now - session.createdAt >= absoluteMs || now - session.lastUsedAt >= idleMs
        ) {
            sessions.remove(token)
            return false
        }
        session.lastUsedAt = now
        return true
    }

    @Synchronized
    fun remove(token: String) {
        sessions.remove(token)
    }

    /** Ends every session, e.g. after a password change. */
    @Synchronized
    fun clear() {
        sessions.clear()
    }

    private fun purge(now: Long) {
        sessions.values.removeAll { now - it.createdAt >= absoluteMs || now - it.lastUsedAt >= idleMs }
    }
}

/**
 * Sign-in throttle. The n-th failure of one IP (n >= 5) locks that IP for 60 s * 2^(n - 5), at most 30 min,
 * counted from that failure; a success forgets the IP. Independently, more than 30 failures within the last
 * 60 s from any IPs lock every IP until the window is down to 30. An IP whose lock ended more than 30 min ago
 * is forgotten and starts again from zero. Thread-safe.
 */
class LoginThrottle(private val clock: () -> Long = System::currentTimeMillis) {
    private class Entry(var failures: Int = 0, var lockedUntil: Long = 0)

    private val perIp = HashMap<String, Entry>()
    private val window = ArrayDeque<Long>()

    /** Milliseconds until [ip] may try again; 0 when it may try now. */
    @Synchronized
    fun lockedForMs(ip: String): Long {
        val now = clock()
        val own = perIp[ip]?.let { it.lockedUntil - now } ?: 0L
        return maxOf(own, globalLockMs(now), 0L)
    }

    @Synchronized
    fun failure(ip: String) {
        val now = clock()
        // Locks that ended more than MAX_LOCK_MS ago are forgotten, so the map does not grow without bound.
        perIp.values.removeAll { it.failures >= LOCK_AFTER && it.lockedUntil + MAX_LOCK_MS <= now }
        window.addLast(now)
        val entry = perIp.getOrPut(ip) { Entry() }
        if (entry.failures < Int.MAX_VALUE) entry.failures++
        if (entry.failures >= LOCK_AFTER) {
            val doublings = minOf(entry.failures - LOCK_AFTER, 20)
            entry.lockedUntil = now + minOf(BASE_LOCK_MS shl doublings, MAX_LOCK_MS)
        }
        prune(now)
    }

    @Synchronized
    fun success(ip: String) {
        perIp.remove(ip)
    }

    /** Number of IPs the throttle currently remembers. */
    @Synchronized
    internal fun trackedIps(): Int = perIp.size

    private fun prune(now: Long) {
        while (window.isNotEmpty() && window.first() <= now - WINDOW_MS) window.removeFirst()
        if (perIp.size > MAX_TRACKED_IPS) perIp.values.removeAll { it.lockedUntil <= now && it.failures < LOCK_AFTER }
    }

    private fun globalLockMs(now: Long): Long {
        prune(now)
        val excess = window.size - GLOBAL_LIMIT
        if (excess <= 0) return 0L
        // The window is back to GLOBAL_LIMIT once the `excess` oldest failures have left it.
        return window[excess - 1] + WINDOW_MS - now
    }

    private companion object {
        const val LOCK_AFTER = 5
        const val BASE_LOCK_MS = 60_000L
        const val MAX_LOCK_MS = 30 * 60_000L
        const val WINDOW_MS = 60_000L
        const val GLOBAL_LIMIT = 30
        const val MAX_TRACKED_IPS = 10_000
    }
}
