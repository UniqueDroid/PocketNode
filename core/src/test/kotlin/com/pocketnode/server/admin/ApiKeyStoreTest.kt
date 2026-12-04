package com.pocketnode.server.admin

import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.pocketnode.server.api.ServerLog
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ApiKeyStoreTest {
    private suspend fun newStore(
        persistence: InMemoryKeyPersistence = InMemoryKeyPersistence(),
        clock: () -> Long = { 1_000L },
    ): ApiKeyStore = ApiKeyStore(persistence, clock).also { it.init() }

    @Test
    fun `writes are refused after a failed load so the stored keys are not overwritten`() = runTest {
        var saves = 0
        var readable = false
        val persistence = object : ApiKeyPersistence {
            override suspend fun load(): List<ApiKey> = if (readable) emptyList() else throw IllegalArgumentException("corrupt")
            override suspend fun save(keys: List<ApiKey>) {
                saves++
            }
        }
        val store = ApiKeyStore(persistence)
        assertFailsWith<IllegalArgumentException> { store.init() }
        assertFailsWith<IllegalStateException> { store.create("Laptop") }
        assertFailsWith<IllegalStateException> { store.importLegacy("pn-old", "Previous key") }
        assertEquals(0, saves)
        // A later successful load lifts the refusal.
        readable = true
        store.init()
        store.create("Laptop")
        assertEquals(1, saves)
    }

    @Test
    fun `created secret has pn_ prefix and 32 hex chars`() = runTest {
        val created = newStore().create("Laptop")
        assertTrue(Regex("pn_[0-9a-f]{32}").matches(created.secret), created.secret)
        assertEquals(created.secret.take(7), created.key.prefix)
        assertTrue(Regex("[0-9a-f]{16}").matches(created.key.id))
        assertEquals(sha256Hex(created.secret), created.key.hash)
        assertEquals(1_000L, created.key.createdAt)
    }

    @Test
    fun `only the hash and prefix are stored`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val created = newStore(persistence).create("Laptop")
        val stored = Json.encodeToString(persistence.saved)
        assertFalse(stored.contains(created.secret))
        assertTrue(stored.contains(created.key.hash))
        assertTrue(stored.contains(created.key.prefix))
    }

    @Test
    fun `authenticate accepts the secret and rejects others`() = runTest {
        val store = newStore()
        val created = store.create("Laptop")
        assertEquals(created.key.id, store.authenticate(created.secret)?.id)
        assertNull(store.authenticate(created.secret + "0"))
        assertNull(store.authenticate("pn_" + "0".repeat(32)))
        assertNull(store.authenticate(""))
    }

    @Test
    fun `blocked key is rejected and unblocking accepts it again`() = runTest {
        val store = newStore()
        val created = store.create("Laptop")
        store.setBlocked(created.key.id, true)
        assertNull(store.authenticate(created.secret))
        assertEquals(0, store.activeCount())
        assertTrue(store.list().single().blocked)
        store.setBlocked(created.key.id, false)
        assertNotNull(store.authenticate(created.secret))
        assertEquals(1, store.activeCount())
    }

    @Test
    fun `deleted key is rejected`() = runTest {
        val store = newStore()
        val a = store.create("A")
        val b = store.create("B")
        store.delete(a.key.id)
        assertNull(store.authenticate(a.secret))
        assertNotNull(store.authenticate(b.secret))
        store.delete(b.key.id) // deleting the last key is allowed
        assertTrue(store.list().isEmpty())
        assertFailsWith<IllegalArgumentException> { store.delete(b.key.id) }
    }

    @Test
    fun `names are trimmed, 1 to 40 chars and unique ignoring case`() = runTest {
        val store = newStore()
        assertEquals("Laptop", store.create("  Laptop ").key.name)
        assertEquals("A key with this name exists", assertFailsWith<IllegalArgumentException> { store.create("LAPTOP") }.message)
        assertEquals("Name must be 1 to 40 characters", assertFailsWith<IllegalArgumentException> { store.create("   ") }.message)
        assertFailsWith<IllegalArgumentException> { store.create("x".repeat(41)) }
        store.create("x".repeat(40))
        val other = store.create("Phone")
        assertFailsWith<IllegalArgumentException> { store.rename(other.key.id, " laptop") }
        store.rename(other.key.id, " Phone 2 ")
        assertTrue(store.list().any { it.name == "Phone 2" })
        store.rename(other.key.id, "PHONE 2") // renaming a key to its own name in another case is fine
        assertEquals("No such key", assertFailsWith<IllegalArgumentException> { store.rename("nope", "Z") }.message)
        assertEquals("No such key", assertFailsWith<IllegalArgumentException> { store.setBlocked("nope", true) }.message)
    }

    @Test
    fun `importLegacy stores an old pn- key with its first 7 characters as prefix`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        val legacy = "pn-" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0U1v"
        assertTrue(store.importLegacy(legacy, "Open WebUI"))
        val key = store.list().single()
        assertEquals("pn-A1b2", key.prefix)
        assertEquals("Open WebUI", key.name)
        assertEquals(sha256Hex(legacy), key.hash)
        assertEquals(key.id, store.authenticate(legacy)?.id)
        assertFalse(Json.encodeToString(persistence.saved).contains(legacy))
    }

    @Test
    fun `importLegacy does nothing when keys exist`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        store.create("Laptop")
        val saves = persistence.saveCount
        assertFalse(store.importLegacy("pn-old-secret", "Open WebUI"))
        assertEquals(1, store.list().size)
        assertEquals(saves, persistence.saveCount)
        assertNull(store.authenticate("pn-old-secret"))
    }

    @Test
    fun `internal secret authenticates but is never listed or saved`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        store.create("Laptop")
        val internal = store.authenticate(store.internalSecret)
        assertNotNull(internal)
        assertEquals(ApiKeyStore.INTERNAL_ID, internal.id)
        assertEquals("internal", ApiKeyStore.INTERNAL_ID)
        assertEquals("App test chat", internal.name)
        assertEquals(1, store.activeCount()) // internal secret is not a counted key
        assertTrue(store.list().none { it.id == ApiKeyStore.INTERNAL_ID })
        assertFalse(Json.encodeToString(persistence.saved).contains(store.internalSecret))
        store.recordUse(ApiKeyStore.INTERNAL_ID) // ignored, must not fail or create entries
        store.flushUsage()
        assertFalse(Json.encodeToString(persistence.saved).contains("internal"))
        assertNotEquals(store.internalSecret, newStore().internalSecret)
    }

    @Test
    fun `recordUse counts in memory and flushUsage saves once`() = runTest {
        var now = 1_000L
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence) { now }
        val key = store.create("Laptop").key
        val savesAfterCreate = persistence.saveCount
        now = 5_000L
        store.recordUse(key.id)
        store.recordUse(key.id)
        now = 6_000L
        store.recordUse(key.id)
        val listed = store.list().single()
        assertEquals(3, listed.requests)
        assertEquals(6_000L, listed.lastUsedAt)
        assertEquals(0, persistence.saved.single().requests) // not saved yet
        assertEquals(savesAfterCreate, persistence.saveCount)
        store.flushUsage()
        assertEquals(savesAfterCreate + 1, persistence.saveCount)
        assertEquals(3, persistence.saved.single().requests)
        assertEquals(6_000L, persistence.saved.single().lastUsedAt)
        store.flushUsage() // no deltas: no save
        assertEquals(savesAfterCreate + 1, persistence.saveCount)
        assertEquals(3, store.list().single().requests)
        store.recordUse("unknown-id") // unknown keys are ignored
        store.flushUsage()
        assertEquals(savesAfterCreate + 1, persistence.saveCount)
        // survives a restart
        val reloaded = newStore(persistence)
        assertEquals(3, reloaded.list().single().requests)
    }

    @Test
    fun `parallel recordUse from 8 coroutines loses no count`() = runTest {
        val store = newStore()
        val key = store.create("Laptop").key
        (1..8).map {
            async(kotlinx.coroutines.Dispatchers.Default) { repeat(1000) { store.recordUse(key.id) } }
        }.awaitAll()
        assertEquals(8000, store.list().single().requests)
        store.flushUsage()
        assertEquals(8000, store.list().single().requests)
    }

    @Test
    fun `usage flush job saves at most every interval`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        val key = store.create("Laptop").key
        val base = persistence.saveCount
        val job = store.startUsageFlush(backgroundScope, 60_000)
        store.recordUse(key.id)
        advanceTimeBy(59_999)
        assertEquals(base, persistence.saveCount)
        advanceTimeBy(2)
        assertEquals(base + 1, persistence.saveCount)
        advanceTimeBy(180_000) // nothing recorded: nothing saved
        assertEquals(base + 1, persistence.saveCount)
        repeat(50) { store.recordUse(key.id) }
        advanceTimeBy(60_000)
        assertEquals(base + 2, persistence.saveCount)
        assertEquals(51, persistence.saved.single().requests)
        job.cancel()
    }

    @Test
    fun `failed flush logs a warning keeps the counts and retries`() = runTest {
        val inner = InMemoryKeyPersistence()
        var failing = false
        val persistence = object : ApiKeyPersistence {
            override suspend fun load() = inner.load()
            override suspend fun save(keys: List<ApiKey>) {
                if (failing) throw java.io.IOException("disk full")
                inner.save(keys)
            }
        }
        val logs = java.util.concurrent.CopyOnWriteArrayList<Triple<ServerLog.Level, String, Throwable?>>()
        val store = ApiKeyStore(persistence, { 1_000L }) { level, message, error -> logs.add(Triple(level, message, error)) }
        store.init()
        val key = store.create("Laptop").key
        val job = store.startUsageFlush(backgroundScope, 60_000)
        failing = true
        repeat(3) { store.recordUse(key.id) }
        advanceTimeBy(60_001)
        assertEquals(1, logs.size)
        assertEquals(ServerLog.Level.WARN, logs[0].first)
        assertTrue(logs[0].third is java.io.IOException)
        assertEquals(3, store.list().single().requests)
        assertEquals(0, inner.saved.single().requests)
        failing = false
        advanceTimeBy(60_000)
        assertEquals(1, logs.size)
        assertEquals(3, inner.saved.single().requests)
        job.cancel()
    }

    @Test
    fun `recordUse concurrent with flushUsage loses no count`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        val key = store.create("Laptop").key
        val recorders = (1..4).map {
            async(kotlinx.coroutines.Dispatchers.Default) { repeat(5000) { store.recordUse(key.id) } }
        }
        val flusher = async(kotlinx.coroutines.Dispatchers.Default) { repeat(200) { store.flushUsage() } }
        (recorders + flusher).awaitAll()
        assertEquals(20_000, store.list().single().requests)
        store.flushUsage()
        assertEquals(20_000, persistence.saved.single().requests)
        assertEquals(20_000, newStore(persistence).list().single().requests)
    }

    @Test
    fun `list never shows a lower count during a slow save`() = runTest {
        val inner = InMemoryKeyPersistence()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var slow = false
        val persistence = object : ApiKeyPersistence {
            override suspend fun load() = inner.load()
            override suspend fun save(keys: List<ApiKey>) {
                if (slow) {
                    entered.complete(Unit)
                    gate.await()
                }
                inner.save(keys)
            }
        }
        val store = ApiKeyStore(persistence, { 1_000L })
        store.init()
        val created = store.create("Laptop")
        repeat(5) { store.recordUse(created.key.id) }
        slow = true
        val flush = launch { store.flushUsage() }
        entered.await()
        assertEquals(5, store.list().single().requests)
        assertEquals(5, store.authenticate(created.secret)?.requests)
        store.recordUse(created.key.id) // arrives during the save
        assertEquals(6, store.list().single().requests)
        gate.complete(Unit)
        flush.join()
        assertEquals(6, store.list().single().requests) // 5 saved + 1 pending, not 11
        assertEquals(5, inner.saved.single().requests)
        store.flushUsage()
        assertEquals(6, inner.saved.single().requests)
    }

    @Test
    fun `flush for a deleted key saves nothing`() = runTest {
        val persistence = InMemoryKeyPersistence()
        val store = newStore(persistence)
        val key = store.create("Laptop").key
        store.recordUse(key.id)
        store.delete(key.id)
        val saves = persistence.saveCount
        store.flushUsage()
        assertEquals(saves, persistence.saveCount)
    }

    private fun assertNotEquals(a: String, b: String) = assertTrue(a != b)
}
