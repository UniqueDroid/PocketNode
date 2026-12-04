package com.pocketnode.server.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The conversation reuse setting as a plain field the engine can read per request without touching DataStore.
 * On until the first value of the setting arrives.
 */
class ConversationReuseSwitch {
    @Volatile
    var enabled: Boolean = true
        private set

    /** Keeps [enabled] in step with [source] until the returned job is cancelled. */
    fun follow(scope: CoroutineScope, source: Flow<Boolean>): Job = scope.launch {
        source.collect { enabled = it }
    }
}
