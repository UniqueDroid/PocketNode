package com.pocketnode.server.admin

import com.pocketnode.server.api.ServerLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** A stored API key. The secret itself is never kept, only its SHA-256 [hash] and a short display [prefix]. */
@Serializable
data class ApiKey(
    val id: String,
    val name: String,
    val hash: String,
    val prefix: String,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
    val requests: Long = 0,
    val blocked: Boolean = false,
)

/** A freshly created key together with its secret, which is shown once and never stored. */
data class CreatedKey(val key: ApiKey, val secret: String)

interface ApiKeyPersistence {
    suspend fun load(): List<ApiKey>
    suspend fun save(keys: List<ApiKey>)
}

/** Keeps keys in memory only (tests, desktop dev run). */
class InMemoryKeyPersistence(initial: List<ApiKey> = emptyList()) : ApiKeyPersistence {
    @Volatile
    var saved: List<ApiKey> = initial
        private set

    @Volatile
    var saveCount: Int = 0
        private set

    override suspend fun load(): List<ApiKey> = saved

    override suspend fun save(keys: List<ApiKey>) {
        saved = keys
        saveCount++
    }
}

fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Another key already has this name (compared ignoring case); the web admin shows its own text for it. */
class KeyNameTakenException : IllegalArgumentException("A key with this name exists")

/** No key has this id (it was deleted meanwhile); the web admin answers 404 for it. */
class NoSuchKeyException : IllegalArgumentException("No such key")

/**
 * The stored keys could not be read at start, so no change is saved (it would replace them). Still an
 * [IllegalStateException], as before; the web admin answers `keys_unreadable` for it.
 */
class KeysUnreadableException : IllegalStateException("The stored API keys could not be read; they are not overwritten")

/**
 * Several API keys, stored as hashes. Reads ([authenticate], [list]) are lock-free and safe from many threads;
 * writes are serialised by a mutex. Request counts are kept as in-memory deltas (see [recordUse])
 * and merged into the persisted keys by [flushUsage].
 */
class ApiKeyStore(
    private val persistence: ApiKeyPersistence,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: ServerLog = ServerLog.Stderr,
) {
    private class Usage(val requests: Long, val lastUsedAt: Long)

    private val random = SecureRandom()
    private val writeLock = Mutex()

    /** Held briefly (never during a save) so readers see persisted counts and pending deltas as one consistent view. */
    private val viewLock = Any()

    @Volatile
    private var keys: List<ApiKey> = emptyList()
    private val usage = ConcurrentHashMap<String, Usage>()

    /** Valid like a key but never stored or listed; for the app's own test chat. Changes with every instance. */
    val internalSecret: String = "pn_internal_" + randomHex(32)
    private val internalHash = sha256Hex(internalSecret)

    /** Set when [init] could not read the stored keys: writes would replace them, so they are refused until a load works. */
    @Volatile
    private var loadFailed = false

    /** Loads the stored keys. If that fails, the error is thrown and every write throws [KeysUnreadableException]. */
    suspend fun init() = writeLock.withLock {
        try {
            keys = persistence.load()
            loadFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadFailed = true
            throw e
        }
    }

    /** All keys sorted by creation time, with pending (not yet saved) usage merged in. */
    fun list(): List<ApiKey> = synchronized(viewLock) { keys.map { merged(it) } }.sortedBy { it.createdAt }

    /** Number of keys that are not blocked. */
    fun activeCount(): Int = keys.count { !it.blocked }

    suspend fun create(name: String): CreatedKey = writeLock.withLock {
        val clean = validName(name, null)
        val secret = "pn_" + randomHex(32)
        val key = ApiKey(newId(), clean, sha256Hex(secret), secret.take(7), clock())
        commit(keys + key)
        CreatedKey(key, secret)
    }

    suspend fun rename(id: String, name: String) = writeLock.withLock {
        val existing = find(id)
        val clean = validName(name, id)
        commit(keys.map { if (it.id == existing.id) it.copy(name = clean) else it })
    }

    suspend fun setBlocked(id: String, blocked: Boolean) = writeLock.withLock {
        val existing = find(id)
        commit(keys.map { if (it.id == existing.id) it.copy(blocked = blocked) else it })
    }

    suspend fun delete(id: String) = writeLock.withLock {
        val existing = find(id)
        commit(keys.filter { it.id != existing.id })
        usage.remove(id)
        Unit
    }

    /** Adopts the single key of an older version as the first key. Does nothing (false) if keys already exist. */
    suspend fun importLegacy(secret: String, name: String): Boolean = writeLock.withLock {
        if (keys.isNotEmpty() || secret.isEmpty()) return@withLock false
        val clean = validName(name, null)
        commit(listOf(ApiKey(newId(), clean, sha256Hex(secret), secret.take(7), clock())))
        true
    }

    /**
     * Returns the matching key, or null. Blocked keys never match. Compares against every key
     * without stopping early, so timing does not reveal which key matched.
     */
    fun authenticate(secret: String): ApiKey? {
        if (secret.isEmpty()) return null
        val hash = sha256Hex(secret).toByteArray(Charsets.UTF_8)
        var found: ApiKey? = null
        for (key in keys) {
            if (MessageDigest.isEqual(hash, key.hash.toByteArray(Charsets.UTF_8)) && !key.blocked) found = key
        }
        val internal = MessageDigest.isEqual(hash, internalHash.toByteArray(Charsets.UTF_8))
        return found?.let { synchronized(viewLock) { merged(it) } } ?: if (internal) {
            ApiKey(INTERNAL_ID, "App test chat", internalHash, internalSecret.take(7), 0)
        } else {
            null
        }
    }

    /** Counts one request in memory; cheap and thread-safe. Unknown ids (including [INTERNAL_ID]) are ignored. */
    fun recordUse(id: String) {
        if (keys.none { it.id == id }) return
        val now = clock()
        usage.compute(id) { _, old -> Usage((old?.requests ?: 0) + 1, maxOf(old?.lastUsedAt ?: 0L, now)) }
    }

    /**
     * Saves pending usage; does nothing without deltas. The deltas stay visible while the save runs and are
     * subtracted only after the new keys are published, so counts never dip. A failed save keeps them.
     */
    suspend fun flushUsage() = writeLock.withLock {
        val snapshot = usage.entries.associate { it.key to it.value }
        if (snapshot.isEmpty()) return@withLock
        val updated = keys.map { key -> snapshot[key.id]?.let { merge(key, it) } ?: key }
        if (snapshot.keys.any { id -> keys.any { it.id == id } }) persistence.save(updated)
        synchronized(viewLock) {
            keys = updated
            snapshot.forEach { (id, saved) ->
                usage.compute(id) { _, current ->
                    val left = (current?.requests ?: 0) - saved.requests
                    if (current == null || left <= 0) null else Usage(left, current.lastUsedAt)
                }
            }
        }
    }

    /** Flushes usage every [intervalMs] (only when something changed) until [scope] ends. */
    fun startUsageFlush(scope: CoroutineScope, intervalMs: Long = 60_000): Job = scope.launch {
        while (isActive) {
            delay(intervalMs)
            try {
                flushUsage()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep going; the deltas stay in memory and the next tick retries.
                log.log(ServerLog.Level.WARN, "Saving API key usage failed; will retry in $intervalMs ms", e)
            }
        }
    }

    private fun merge(key: ApiKey, delta: Usage) =
        key.copy(requests = key.requests + delta.requests, lastUsedAt = maxOf(key.lastUsedAt ?: 0L, delta.lastUsedAt))

    private fun merged(key: ApiKey): ApiKey = usage[key.id]?.let { merge(key, it) } ?: key

    private suspend fun commit(updated: List<ApiKey>) {
        if (loadFailed) throw KeysUnreadableException()
        persistence.save(updated)
        keys = updated
    }

    private fun find(id: String): ApiKey = keys.firstOrNull { it.id == id } ?: throw NoSuchKeyException()

    private fun validName(name: String, ownId: String?): String {
        val clean = name.trim()
        require(clean.length in 1..40) { "Name must be 1 to 40 characters" }
        if (keys.any { it.id != ownId && it.name.equals(clean, ignoreCase = true) }) throw KeyNameTakenException()
        return clean
    }

    private fun newId(): String {
        while (true) {
            val id = randomHex(16)
            if (keys.none { it.id == id }) return id
        }
    }

    private fun randomHex(chars: Int): String {
        val bytes = ByteArray((chars + 1) / 2).also(random::nextBytes)
        return bytes.joinToString("") { "%02x".format(it) }.take(chars)
    }

    companion object {
        /** Id of the synthetic key [authenticate] returns for [internalSecret]. */
        const val INTERNAL_ID = "internal"
    }
}
