package com.pocketnode.server.service

/** Texts of the notification, from the string resources. A type of its own so that [notificationText] is testable without Android. */
class NotificationTexts(
    val stopped: String,
    val starting: String,
    val running: (address: String, model: String, accelerator: String) -> String,
    val noModel: String,
    val loading: (model: String) -> String,
    val failed: (cause: FailureCause) -> String,
    val blockedByOptimization: String,
)

fun notificationText(status: ServerStatus, address: String?, texts: NotificationTexts): String = when (status) {
    ServerStatus.Stopped -> texts.stopped
    ServerStatus.Starting -> texts.starting
    is ServerStatus.Failed -> texts.failed(status.cause)
    ServerStatus.BlockedByOptimization -> texts.blockedByOptimization
    is ServerStatus.Running -> {
        val engine = status.engine
        val model = engine.loaded?.id ?: engine.loading?.let(texts.loading) ?: texts.noModel
        val accelerator = engine.loaded?.accelerator?.name ?: "–"
        texts.running("${address.orEmpty()}:${status.port}", model, accelerator)
    }
}

/** The single action the notification offers. */
enum class NotificationAction { START, STOP }

/**
 * Stopped offers "Start". Failed offers "Start" (retry) and "Stop", because a failed server still holds the foreground
 * service and the locks. Everything on its way up or serving offers "Stop".
 */
fun notificationActions(status: ServerStatus): List<NotificationAction> = when (status) {
    ServerStatus.Stopped -> listOf(NotificationAction.START)
    is ServerStatus.Failed -> listOf(NotificationAction.START, NotificationAction.STOP)
    ServerStatus.Starting, is ServerStatus.Running, ServerStatus.BlockedByOptimization -> listOf(NotificationAction.STOP)
}
