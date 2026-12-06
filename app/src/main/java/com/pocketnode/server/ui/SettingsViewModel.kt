package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.admin.PasswordHasher
import com.pocketnode.server.hardware.NetworkAddress
import com.pocketnode.server.models.pickedFolderPath
import com.pocketnode.server.settings.AcceleratorPreference
import com.pocketnode.server.settings.Settings
import com.pocketnode.server.settings.SettingsChanges
import com.pocketnode.server.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface SettingsMessage {
    data object InvalidPort : SettingsMessage
    /** The picked folder is not on the device's storage (cloud or downloads provider). */
    data object FolderNotOnDevice : SettingsMessage
}

/** Why the admin password dialog refuses the input; the UI turns it into text. */
enum class PasswordMessage { TooShort, Mismatch, Failed }

/** `http://<ip>:<port>/admin/` on the first local address (Wi-Fi first), or `null` without any. */
fun adminAddress(addresses: List<NetworkAddress>, port: Int): String? =
    orderedAddresses(addresses).firstOrNull()?.let { "http://${it.ip}:$port/admin/" }

private const val ADDRESS_REFRESH_MS = 5_000L

/**
 * Every change goes through [SettingsChanges], like the web admin's: port, accelerator, model switch, CORS and idle
 * unload restart a running server; the auth switch and the rest apply without a restart.
 */
class SettingsViewModel(
    store: SettingsStore,
    private val changes: SettingsChanges,
    /** The encoded admin password, `null` when none is set. */
    passwordHash: Flow<String?> = flowOf(null),
    /** Sets the admin password or, with `null`, removes it (ends all web sessions); hashes off the main thread. */
    private val setPassword: suspend (String?) -> Unit = {},
    /** Local network addresses; polled while the settings are shown. */
    addresses: () -> List<NetworkAddress> = { emptyList() },
) : ViewModel() {
    val settings: StateFlow<Settings?> = store.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Whether an admin password is set; `null` until it is read. */
    val adminPasswordSet: StateFlow<Boolean?> =
        passwordHash.map<String?, Boolean?> { it != null }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val addressPoll: Flow<List<NetworkAddress>> = flow {
        while (true) {
            emit(addresses())
            delay(ADDRESS_REFRESH_MS)
        }
    }.flowOn(Dispatchers.IO)

    /** Address of the web admin with the current port; `null` without a network address. */
    val adminAddress: StateFlow<String?> = combine(settings.filterNotNull(), addressPoll) { current, found ->
        adminAddress(found, current.port)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val mutablePasswordMessage = MutableStateFlow<PasswordMessage?>(null)
    val passwordMessage: StateFlow<PasswordMessage?> = mutablePasswordMessage.asStateFlow()

    /** Sets or changes the admin password; refused (with [passwordMessage]) when too short or not typed twice alike. */
    fun setAdminPassword(password: String, repeat: String): Job = viewModelScope.launch {
        when {
            password.length < PasswordHasher.MIN_LENGTH -> mutablePasswordMessage.value = PasswordMessage.TooShort
            password != repeat -> mutablePasswordMessage.value = PasswordMessage.Mismatch
            else -> writePassword(password)
        }
    }

    fun removeAdminPassword(): Job = viewModelScope.launch { writePassword(null) }

    fun clearPasswordMessage() {
        mutablePasswordMessage.value = null
    }

    private suspend fun writePassword(password: String?) {
        try {
            setPassword(password)
            mutablePasswordMessage.value = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutablePasswordMessage.value = PasswordMessage.Failed
        }
    }

    private val mutableMessage = MutableStateFlow<SettingsMessage?>(null)
    val message: StateFlow<SettingsMessage?> = mutableMessage.asStateFlow()

    fun setPort(text: String): Job = viewModelScope.launch {
        val port = text.trim().toIntOrNull()
        if (port == null || port !in Settings.PORT_RANGE) {
            mutableMessage.value = SettingsMessage.InvalidPort
            return@launch
        }
        mutableMessage.value = null
        change { it.copy(port = port) }
    }

    fun setAccelerator(value: AcceleratorPreference): Job = viewModelScope.launch { change { it.copy(accelerator = value) } }

    fun setAutoSwitch(value: Boolean): Job = viewModelScope.launch { change { it.copy(autoSwitch = value) } }

    fun setCors(value: Boolean): Job = viewModelScope.launch { change { it.copy(corsEnabled = value) } }

    fun setIdleUnloadMinutes(minutes: Int): Job = viewModelScope.launch { change { it.copy(idleUnloadMinutes = minutes) } }

    fun setAutostart(value: Boolean): Job = viewModelScope.launch { change { it.copy(autostart = value) } }

    fun setServerModeOnStart(value: Boolean): Job = viewModelScope.launch { change { it.copy(serverModeOnStart = value) } }

    /** No server restart: the engine reads the switch per request. */
    fun setConversationReuse(value: Boolean): Job = viewModelScope.launch { change { it.copy(conversationReuse = value) } }

    /** No server restart: the engine reads the size on the next model load. */
    fun setContextTokens(tokens: Int): Job = viewModelScope.launch { change { it.copy(contextTokens = tokens) } }

    /** No server restart: the image download reads the switch per request. */
    fun setInternetAccess(value: Boolean): Job = viewModelScope.launch { change { it.copy(internetAccess = value) } }

    fun setAuthDisabled(value: Boolean): Job = viewModelScope.launch { change { it.copy(authDisabled = value) } }

    /**
     * Saves the folder of a picker result; a provider or document id that is not on the device storage saves nothing and
     * sets [SettingsMessage.FolderNotOnDevice]. No server restart: the catalog reads the folder per call.
     */
    fun onFolderPicked(authority: String?, documentId: String?, externalRoot: String): Job = viewModelScope.launch {
        val path = pickedFolderPath(authority, documentId, externalRoot)
        if (path == null) {
            mutableMessage.value = SettingsMessage.FolderNotOnDevice
            return@launch
        }
        mutableMessage.value = null
        change { it.copy(modelFolder = path) }
    }

    fun clearFolder(): Job = viewModelScope.launch {
        mutableMessage.value = null
        change { it.copy(modelFolder = null) }
    }

    private suspend fun change(transform: (Settings) -> Settings) {
        changes.apply(transform)
    }
}
