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
 * Entlädt das Modell, wenn [timeoutMs] lang nichts lief und nichts wartete.
 * Die nächste Anfrage lädt es wie gewohnt neu. Jede Generierung startet die Frist neu.
 */
class IdleUnloader(
    private val engine: EngineManager,
    private val timeoutMs: Long,
    private val scope: CoroutineScope,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(): Job = scope.launch {
        engine.state
            // StateFlow verschluckt Zwischenzustände; der Zähler macht jede Generierung sichtbar.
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
