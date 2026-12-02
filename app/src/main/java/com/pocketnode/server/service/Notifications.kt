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

/** Stopped and failed offer "Start" (retry); everything that is on its way up or serving offers "Stop". */
fun notificationAction(status: ServerStatus): NotificationAction = when (status) {
    ServerStatus.Stopped, is ServerStatus.Failed -> NotificationAction.START
    ServerStatus.Starting, is ServerStatus.Running, ServerStatus.BlockedByOptimization -> NotificationAction.STOP
}
