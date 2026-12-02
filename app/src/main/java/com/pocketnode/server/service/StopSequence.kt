package com.pocketnode.server.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin

/**
 * The order of a user stop. The status collector is cancelled and joined first, so that the status emitted by
 * [stopController] cannot re-post a notification; [postFinal] is therefore the last notification that is posted.
 */
suspend fun runStopSequence(
    statusJob: Job?,
    markNotWanted: suspend () -> Unit,
    stopController: suspend () -> Unit,
    detachForeground: () -> Unit,
    postFinal: () -> Unit,
) {
    statusJob?.cancelAndJoin()
    markNotWanted()
    stopController()
    detachForeground()
    postFinal()
}
