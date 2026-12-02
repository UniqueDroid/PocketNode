package com.pocketnode.server.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.pocketnode.server.R
import com.pocketnode.server.service.FailureCause

/** Pure mapping from a server failure cause to its text. */
fun causeText(cause: FailureCause): ReasonText = when (cause) {
    is FailureCause.PortInUse -> ReasonText.Localized(R.string.server_failure_port_in_use, listOf(cause.port))
    is FailureCause.Raw -> ReasonText.Raw(cause.message)
}

/** Resolves a [ReasonText] with a `getString(id, args)`-style function (for non-Compose callers such as the service). */
fun ReasonText.format(getString: (Int, Array<Any>) -> String): String = when (this) {
    is ReasonText.Localized -> getString(text, args.toTypedArray())
    is ReasonText.Raw -> text
}

@Composable
fun causeString(cause: FailureCause): String = when (val text = causeText(cause)) {
    is ReasonText.Localized -> stringResource(text.text, *text.args.toTypedArray())
    is ReasonText.Raw -> text.text
}
