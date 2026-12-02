package com.pocketnode.server.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.pocketnode.server.R
import com.pocketnode.server.models.FailureReason

/** Text of a [FailureReason]: a string resource with arguments, or a system message shown unchanged. */
sealed interface ReasonText {
    data class Localized(@StringRes val text: Int, val args: List<Any> = emptyList()) : ReasonText
    data class Raw(val text: String) : ReasonText
}

/** Pure mapping from a reason to its text; `null` (no reason known) becomes an empty raw text. */
fun reasonText(reason: FailureReason?): ReasonText = when (reason) {
    null -> ReasonText.Raw("")
    FailureReason.OnlyHttpsModelLinks -> ReasonText.Localized(R.string.reason_only_https_model_links)
    is FailureReason.DownloadAlreadyRunning -> ReasonText.Localized(R.string.reason_download_already_running, listOf(reason.id))
    FailureReason.LowStorage -> ReasonText.Localized(R.string.reason_low_storage)
    is FailureReason.InsufficientStorage -> ReasonText.Localized(R.string.reason_insufficient_storage, listOf(reason.requiredMb))
    FailureReason.DownloadCancelled -> ReasonText.Localized(R.string.reason_download_cancelled)
    is FailureReason.DownloadError -> ReasonText.Localized(R.string.reason_download_error, listOf(reason.code))
    FailureReason.DownloadFileMissing -> ReasonText.Localized(R.string.reason_download_file_missing)
    FailureReason.LinkIsWebPage -> ReasonText.Localized(R.string.reason_link_is_web_page)
    FailureReason.DownloadRenameFailed -> ReasonText.Localized(R.string.reason_download_rename_failed)
    is FailureReason.WrongExtension -> ReasonText.Localized(R.string.reason_wrong_extension, listOf(reason.extension))
    FailureReason.ImportRenameFailed -> ReasonText.Localized(R.string.reason_import_rename_failed)
    FailureReason.FileNotReadable -> ReasonText.Localized(R.string.reason_file_not_readable)
    FailureReason.ReadError -> ReasonText.Localized(R.string.reason_read_error)
    is FailureReason.Raw -> ReasonText.Raw(reason.text)
}

@Composable
fun reasonString(reason: FailureReason?): String = when (val text = reasonText(reason)) {
    is ReasonText.Localized -> stringResource(text.text, *text.args.toTypedArray())
    is ReasonText.Raw -> text.text
}
