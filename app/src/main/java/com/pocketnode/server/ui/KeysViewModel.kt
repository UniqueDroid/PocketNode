package com.pocketnode.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pocketnode.server.admin.ApiKey
import com.pocketnode.server.admin.ApiKeyStore
import com.pocketnode.server.admin.KeyNameTakenException
import com.pocketnode.server.admin.NoSuchKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/** Why a key action failed; the UI turns it into text. */
enum class KeysMessage {
    /** Another key already has this name. */
    NameTaken,

    /** The name is empty or longer than 40 characters. */
    InvalidName,

    /** The stored keys could not be read at the start, so changes are refused (restart the app). */
    Unavailable,

    /** Saving failed. */
    Failed,
}

/**
 * The keys screen. [ready] completes once the keys are loaded; nothing is written before: a save before the load would
 * replace the stored list. The store has no change notification, so the list is read again after every action.
 */
class KeysViewModel(
    private val store: ApiKeyStore,
    private val ready: suspend () -> Unit = {},
) : ViewModel() {
    private val mutableKeys = MutableStateFlow<List<ApiKey>>(emptyList())
    val keys: StateFlow<List<ApiKey>> = mutableKeys.asStateFlow()

    private val mutableLoaded = MutableStateFlow(false)

    /** The list is read at least once; before that an empty list means "not loaded", not "no keys". */
    val loaded: StateFlow<Boolean> = mutableLoaded.asStateFlow()

    private val mutableSecret = MutableStateFlow<String?>(null)

    /** The secret of the key just created. Only in memory, only until [dismissSecret]. */
    val createdSecret: StateFlow<String?> = mutableSecret.asStateFlow()

    private val mutableMessage = MutableStateFlow<KeysMessage?>(null)
    val message: StateFlow<KeysMessage?> = mutableMessage.asStateFlow()

    fun refresh(): Job = viewModelScope.launch {
        ready()
        reload()
    }

    fun create(name: String): Job = act { mutableSecret.value = store.create(name).secret }

    fun rename(id: String, name: String): Job = act { store.rename(id, name) }

    fun setBlocked(id: String, blocked: Boolean): Job = act { store.setBlocked(id, blocked) }

    fun delete(id: String): Job = act { store.delete(id) }

    /** Forgets the secret; it cannot be shown again. */
    fun dismissSecret() {
        mutableSecret.value = null
    }

    fun clearMessage() {
        mutableMessage.value = null
    }

    private fun act(block: suspend () -> Unit): Job = viewModelScope.launch {
        try {
            ready()
            block()
            mutableMessage.value = null
        } catch (e: CancellationException) {
            throw e
        } catch (_: KeyNameTakenException) {
            mutableMessage.value = KeysMessage.NameTaken
        } catch (_: NoSuchKeyException) {
            // A key that vanished meanwhile (deleted in the web admin) is no error; the refreshed list shows it.
            mutableMessage.value = null
        } catch (_: SerializationException) {
            // Also an IllegalArgumentException, but not a name problem: the stored list could not be encoded.
            mutableMessage.value = KeysMessage.Failed
        } catch (_: IllegalArgumentException) {
            mutableMessage.value = KeysMessage.InvalidName
        } catch (_: IllegalStateException) {
            mutableMessage.value = KeysMessage.Unavailable
        } catch (_: Exception) {
            mutableMessage.value = KeysMessage.Failed
        } finally {
            reload()
        }
    }

    private fun reload() {
        mutableKeys.value = store.list()
        mutableLoaded.value = true
    }
}
