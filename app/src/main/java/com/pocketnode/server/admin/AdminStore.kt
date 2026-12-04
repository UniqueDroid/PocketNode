package com.pocketnode.server.admin

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.pocketnode.server.api.ServerLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * API keys and the admin password in the app's settings DataStore (the same file as `SettingsStore`, so the
 * migration can read the old plain key). Keys are stored as a JSON list of [ApiKey] (hashes only, never a
 * secret); the password only as its [PasswordHasher] encoding.
 */
class AdminStore(
    private val dataStore: DataStore<Preferences>,
    /** Called after every password change or removal; the app ends all admin sessions there. */
    private val onPasswordChanged: () -> Unit = {},
    private val log: ServerLog = ServerLog.Stderr,
) : ApiKeyPersistence {
    private object Keys {
        val apiKeys = stringPreferencesKey("api_keys")
        val passwordHash = stringPreferencesKey("admin_password_hash")

        /** The single plain key of stage 8 and before; read once by [migrateLegacyKey], then removed. */
        val legacyApiKey = stringPreferencesKey("api_key")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(ApiKey.serializer())

    /** The encoded admin password; `null` when none is set (the web admin is off then). */
    val passwordHash: Flow<String?> = dataStore.data.map { it[Keys.passwordHash] }

    override suspend fun load(): List<ApiKey> =
        dataStore.data.first()[Keys.apiKeys]?.let { json.decodeFromString(listSerializer, it) } ?: emptyList()

    override suspend fun save(keys: List<ApiKey>) {
        val text = json.encodeToString(listSerializer, keys)
        dataStore.edit { it[Keys.apiKeys] = text }
    }

    /**
     * Sets the admin password ([PasswordHasher.MIN_LENGTH] characters at least) or, with `null`, removes it.
     * Either way all admin sessions end. Hashing takes a noticeable time and runs off the calling thread.
     */
    suspend fun setPassword(password: String?) {
        if (password == null) {
            dataStore.edit { it.remove(Keys.passwordHash) }
        } else {
            require(password.length >= PasswordHasher.MIN_LENGTH) {
                "The password must have at least ${PasswordHasher.MIN_LENGTH} characters"
            }
            val hash = withContext(Dispatchers.Default) { PasswordHasher.hash(password) }
            dataStore.edit { it[Keys.passwordHash] = hash }
        }
        onPasswordChanged()
    }

    /**
     * Moves the plain key of an older version into [store] as "Previous key" (if the store has no keys yet) and
     * removes the plain value, but only once [store] holds that key: if other keys exist without it (e.g. a list
     * that replaced an unreadable one), the plain value is its only copy and stays, with a warning. Idempotent.
     * [store] must be initialised from this persistence; after a failed load it throws [IllegalStateException].
     */
    suspend fun migrateLegacyKey(store: ApiKeyStore) {
        val legacy = dataStore.data.first()[Keys.legacyApiKey] ?: return
        if (legacy.isNotBlank()) {
            store.importLegacy(legacy, LEGACY_KEY_NAME)
            val hash = sha256Hex(legacy)
            if (store.list().none { it.hash == hash }) {
                log.log(ServerLog.Level.WARN, "The key of the previous version is not among the stored keys; it is kept and not migrated", null)
                return
            }
        }
        // Saved first, removed second: a crash in between leaves the plain value, and the next start removes it.
        dataStore.edit { it.remove(Keys.legacyApiKey) }
    }

    private companion object {
        const val LEGACY_KEY_NAME = "Previous key"
    }
}
