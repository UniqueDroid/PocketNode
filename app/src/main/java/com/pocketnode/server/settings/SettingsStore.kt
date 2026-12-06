package com.pocketnode.server.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.pocketnode.server.engine.CONTEXT_SIZES
import com.pocketnode.server.engine.DEFAULT_CONTEXT_TOKENS
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * App settings in the Preferences DataStore. The same file holds the API keys and the admin password
 * (see `AdminStore`); [update] writes only the keys below and leaves those alone.
 */
class SettingsStore(private val dataStore: DataStore<Preferences>) {
    private object Keys {
        val port = intPreferencesKey("port")
        val authDisabled = booleanPreferencesKey("auth_disabled")
        val selectedModel = stringPreferencesKey("selected_model")
        val accelerator = stringPreferencesKey("accelerator")
        val autoSwitch = booleanPreferencesKey("auto_switch")
        val corsEnabled = booleanPreferencesKey("cors_enabled")
        val serverWanted = booleanPreferencesKey("server_wanted")
        val autostart = booleanPreferencesKey("autostart")
        val idleUnloadMinutes = intPreferencesKey("idle_unload_minutes")
        val serverModeOnStart = booleanPreferencesKey("server_mode_on_start")
        val modelFolder = stringPreferencesKey("model_folder")
        val conversationReuse = booleanPreferencesKey("conversation_reuse")
        val internetAccess = booleanPreferencesKey("internet_access")
        val contextTokens = intPreferencesKey("context_tokens")
    }

    val settings: Flow<Settings> = dataStore.data.map { it.toSettings() }

    suspend fun current(): Settings = settings.first()

    /**
     * Throws [IllegalArgumentException] for a port outside 1024 to 65535, idle minutes outside 0 to 240 or a context size
     * not in [CONTEXT_SIZES]. Nothing is saved then.
     */
    suspend fun update(transform: (Settings) -> Settings) {
        dataStore.edit { prefs ->
            val next = transform(prefs.toSettings())
            require(next.port in Settings.PORT_RANGE) { "The port must be between 1024 and 65535" }
            require(next.idleUnloadMinutes in Settings.IDLE_UNLOAD_RANGE) { "Idle unload: 0 to 240 minutes" }
            require(next.contextTokens in CONTEXT_SIZES) { "Context size: one of ${CONTEXT_SIZES.joinToString()}" }
            prefs[Keys.port] = next.port
            prefs[Keys.authDisabled] = next.authDisabled
            if (next.selectedModel != null) prefs[Keys.selectedModel] = next.selectedModel else prefs.remove(Keys.selectedModel)
            prefs[Keys.accelerator] = next.accelerator.name
            prefs[Keys.autoSwitch] = next.autoSwitch
            prefs[Keys.corsEnabled] = next.corsEnabled
            prefs[Keys.serverWanted] = next.serverWanted
            prefs[Keys.autostart] = next.autostart
            prefs[Keys.idleUnloadMinutes] = next.idleUnloadMinutes
            prefs[Keys.serverModeOnStart] = next.serverModeOnStart
            if (next.modelFolder != null) prefs[Keys.modelFolder] = next.modelFolder else prefs.remove(Keys.modelFolder)
            prefs[Keys.conversationReuse] = next.conversationReuse
            prefs[Keys.internetAccess] = next.internetAccess
            prefs[Keys.contextTokens] = next.contextTokens
        }
    }

    private fun Preferences.toSettings() = Settings(
        port = this[Keys.port] ?: Settings.DEFAULT_PORT,
        authDisabled = this[Keys.authDisabled] ?: false,
        selectedModel = this[Keys.selectedModel],
        accelerator = this[Keys.accelerator]
            ?.let { name -> AcceleratorPreference.entries.firstOrNull { it.name == name } }
            ?: AcceleratorPreference.AUTO,
        autoSwitch = this[Keys.autoSwitch] ?: true,
        corsEnabled = this[Keys.corsEnabled] ?: false,
        serverWanted = this[Keys.serverWanted] ?: false,
        autostart = this[Keys.autostart] ?: false,
        idleUnloadMinutes = this[Keys.idleUnloadMinutes] ?: 0,
        serverModeOnStart = this[Keys.serverModeOnStart] ?: false,
        modelFolder = this[Keys.modelFolder],
        conversationReuse = this[Keys.conversationReuse] ?: true,
        internetAccess = this[Keys.internetAccess] ?: true,
        // A size no longer offered (or a damaged value) reads as the default instead of failing every save.
        contextTokens = this[Keys.contextTokens]?.takeIf { it in CONTEXT_SIZES } ?: DEFAULT_CONTEXT_TOKENS,
    )
}
