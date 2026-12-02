package com.pocketnode.server.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Unloads the model if nothing ran and nothing waited for [timeoutMs].
 * The next request reloads it as usual. Every generation restarts the timeout.
 */
class IdleUnloader(
    private val engine: EngineManager,
    private val timeoutMs: Long,
    private val scope: CoroutineScope,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(): Job = scope.launch {
        engine.state
            // StateFlow swallows intermediate states; the counter makes every generation visible.
            .map { (it.loaded != null && it.loading == null && !it.running && it.waiting == 0) to it.finished }
            .distinctUntilChanged()
            .collectLatest { (idle, _) ->
                if (idle) {
                    delay(timeoutMs)
                    engine.unloadIfIdle()
                }
            }
    }
}
