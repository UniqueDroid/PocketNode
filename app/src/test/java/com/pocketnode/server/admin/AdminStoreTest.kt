package com.pocketnode.server.admin

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.pocketnode.server.api.ServerLog
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminStoreTest {
    @TempDir
    lateinit var dir: File
    private val scopes = mutableListOf<CoroutineScope>()

    /** The app's settings file; a second call after [closeAll] reopens it like a new process would. */
    private fun dataStore(): DataStore<Preferences> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return PreferenceDataStoreFactory.create(scope = scope) { File(dir, "settings.preferences_pb") }
    }

    private suspend fun closeAll() {
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        scopes.clear()
    }

    @AfterTest
    fun tearDown() = runBlocking { closeAll() }

    private suspend fun writeLegacy(store: DataStore<Preferences>, value: String) {
        store.edit { it[LEGACY_PREF] = value }
    }

    private suspend fun keysOf(admin: AdminStore) = ApiKeyStore(admin).also { it.init() }

    @Test
    fun `migration moves the old key into the store and removes the plain value`() = runBlocking {
        val data = dataStore()
        writeLegacy(data, LEGACY)
        val admin = AdminStore(data)
        val keys = keysOf(admin)
        // The app passes the name in the device language at migration time.
        admin.migrateLegacyKey(keys, "Bisheriger Schlüssel")
        val key = keys.list().single()
        assertEquals("Bisheriger Schlüssel", key.name)
        assertEquals(LEGACY.take(7), key.prefix)
        assertEquals(sha256Hex(LEGACY), key.hash)
        val prefs = data.data.first()
        assertNull(prefs[LEGACY_PREF])
        // The secret is nowhere in the file any more, only its hash.
        assertFalse(prefs.asMap().values.any { LEGACY in it.toString() })
    }

    @Test
    fun `old key authenticates after migration`() = runBlocking {
        val data = dataStore()
        writeLegacy(data, LEGACY)
        val admin = AdminStore(data)
        admin.migrateLegacyKey(keysOf(admin), "Previous key")
        // A later process start reads the migrated key from the file.
        closeAll()
        val reopened = keysOf(AdminStore(dataStore()))
        assertEquals("Previous key", reopened.authenticate(LEGACY)?.name)
        assertNull(reopened.authenticate("pn-other"))
    }

    @Test
    fun `second migration adds nothing`() = runBlocking {
        val data = dataStore()
        writeLegacy(data, LEGACY)
        val admin = AdminStore(data)
        val keys = keysOf(admin)
        admin.migrateLegacyKey(keys, "Previous key")
        val first = keys.list().single()
        admin.migrateLegacyKey(keys, "Previous key")
        val again = keysOf(admin)
        admin.migrateLegacyKey(again, "Previous key")
        assertEquals(listOf(first), again.list())
        assertEquals(listOf(first), keys.list())
    }

    @Test
    fun `a leftover plain key is removed once the store holds it`() = runBlocking {
        val data = dataStore()
        val admin = AdminStore(data)
        val keys = keysOf(admin)
        keys.importLegacy(LEGACY, "Previous key")
        // As if an earlier run saved the key but stopped before removing the plain value.
        writeLegacy(data, LEGACY)
        admin.migrateLegacyKey(keys, "Previous key")
        assertEquals(LEGACY.take(7), keys.list().single().prefix)
        assertNull(data.data.first()[LEGACY_PREF])
    }

    @Test
    fun `a plain key the stored keys do not hold is kept`() = runBlocking {
        val data = dataStore()
        val warnings = mutableListOf<String>()
        val admin = AdminStore(data, log = { level, message, _ -> if (level == ServerLog.Level.WARN) warnings += message })
        val keys = keysOf(admin)
        // E.g. a list that replaced an unreadable one: the old key is not in it, so its only copy must stay.
        val created = keys.create("Laptop")
        writeLegacy(data, LEGACY)
        admin.migrateLegacyKey(keys, "Previous key")
        assertEquals(LEGACY, data.data.first()[LEGACY_PREF])
        assertEquals(listOf(created.key.id), keys.list().map { it.id })
        assertEquals(1, warnings.size, warnings.toString())
    }

    @Test
    fun `an unreadable key list is neither overwritten nor migrated`() = runBlocking {
        val data = dataStore()
        data.edit { it[KEYS_PREF] = "not json" }
        writeLegacy(data, LEGACY)
        val admin = AdminStore(data)
        val keys = ApiKeyStore(admin)
        assertFailsWith<IllegalArgumentException> { keys.init() }
        assertFailsWith<IllegalStateException> { admin.migrateLegacyKey(keys, "Previous key") }
        assertFailsWith<IllegalStateException> { keys.create("Laptop") }
        val prefs = data.data.first()
        assertEquals("not json", prefs[KEYS_PREF])
        assertEquals(LEGACY, prefs[LEGACY_PREF])
    }

    @Test
    fun `fresh install creates no key`() = runBlocking {
        val data = dataStore()
        val admin = AdminStore(data)
        val keys = keysOf(admin)
        admin.migrateLegacyKey(keys, "Previous key")
        assertEquals(emptyList(), keys.list())
        assertEquals(0, keys.activeCount())
        assertEquals(emptyList(), keysOf(admin).list())
        // Reading the settings must not create a key either (the old store generated one on first read).
        SettingsStore(data).current()
        assertNull(data.data.first()[LEGACY_PREF])
    }

    @Test
    fun `password set, verify, change ends sessions, remove disables admin`() = runBlocking {
        val sessions = SessionStore()
        val admin = AdminStore(dataStore(), onPasswordChanged = sessions::clear)
        assertNull(admin.passwordHash.first())
        assertFailsWith<IllegalArgumentException> { admin.setPassword("short") }
        assertNull(admin.passwordHash.first())

        // Sessions are bound to a hash; what matters here is that every change ends them all.
        val before = sessions.create(OLD_HASH)
        admin.setPassword("correct horse")
        val hash = assertNotNull(admin.passwordHash.first())
        assertTrue(hash.startsWith("pbkdf2-sha256$"))
        assertFalse("correct horse" in hash)
        assertTrue(PasswordHasher.verify("correct horse", hash))
        assertFalse(PasswordHasher.verify("wrong horse", hash))
        assertFalse(sessions.valid(before, OLD_HASH))

        val during = sessions.create(hash)
        admin.setPassword("battery staple")
        val changed = assertNotNull(admin.passwordHash.first())
        assertTrue(PasswordHasher.verify("battery staple", changed))
        assertFalse(PasswordHasher.verify("correct horse", changed))
        assertFalse(sessions.valid(during, hash))

        val last = sessions.create(changed)
        admin.setPassword(null)
        assertNull(admin.passwordHash.first())
        assertFalse(sessions.valid(last, changed))
    }

    @Test
    fun `keys survive a new AdminStore on the same DataStore`() = runBlocking {
        val data = dataStore()
        val first = keysOf(AdminStore(data))
        val created = first.create("Open WebUI")
        first.setBlocked(first.create("Old phone").key.id, true)
        first.recordUse(created.key.id)
        first.flushUsage()
        // A settings change writes the same file and must leave the keys alone.
        SettingsStore(data).update { it.copy(port = 9090) }

        val second = keysOf(AdminStore(data))
        assertEquals(first.list(), second.list())
        assertEquals(1, second.list().first { it.id == created.key.id }.requests)
        assertEquals(created.key.id, second.authenticate(created.secret)?.id)
        assertEquals(1, second.activeCount())

        closeAll()
        val reopened = keysOf(AdminStore(dataStore()))
        assertEquals(first.list(), reopened.list())
    }

    private companion object {
        val LEGACY_PREF = stringPreferencesKey("api_key")
        val KEYS_PREF = stringPreferencesKey("api_keys")
        const val LEGACY = "pn-A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0U1v"
        const val OLD_HASH = "pbkdf2-sha256\$1\$c2FsdA==\$aGFzaA=="
    }
}
