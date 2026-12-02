package com.pocketnode.server.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin

/**
 * The order of a start. The status collector is replaced after [startController] returns, so its first post is
 * always the real current status: a start that leaves the status unchanged (StateFlow does not re-emit) cannot
 * leave the provisional "Starting" notification behind, and a fresh collector never flashes a stale value first.
 * Returns the new collector.
 */
suspend fun runStartSequence(
    oldStatusJob: Job?,
    ensureForeground: () -> Unit,
    markWanted: suspend () -> Unit,
    startController: suspend () -> Unit,
    launchCollector: () -> Job,
): Job {
    ensureForeground()
    markWanted()
    startController()
    oldStatusJob?.cancelAndJoin()
    return launchCollector()
}
