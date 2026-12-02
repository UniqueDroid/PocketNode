package com.pocketnode.server.ui

import com.pocketnode.server.R
import com.pocketnode.server.models.FailureReason
import kotlin.test.Test
import kotlin.test.assertEquals

class FailureReasonTextsTest {
    @Test
    fun `reasons without detail map to their string resource`() {
        assertEquals(ReasonText.Localized(R.string.reason_only_https_model_links), reasonText(FailureReason.OnlyHttpsModelLinks))
        assertEquals(ReasonText.Localized(R.string.reason_low_storage), reasonText(FailureReason.LowStorage))
        assertEquals(ReasonText.Localized(R.string.reason_download_cancelled), reasonText(FailureReason.DownloadCancelled))
        assertEquals(ReasonText.Localized(R.string.reason_download_file_missing), reasonText(FailureReason.DownloadFileMissing))
        assertEquals(ReasonText.Localized(R.string.reason_link_is_web_page), reasonText(FailureReason.LinkIsWebPage))
        assertEquals(ReasonText.Localized(R.string.reason_download_rename_failed), reasonText(FailureReason.DownloadRenameFailed))
        assertEquals(ReasonText.Localized(R.string.reason_import_rename_failed), reasonText(FailureReason.ImportRenameFailed))
        assertEquals(ReasonText.Localized(R.string.reason_file_not_readable), reasonText(FailureReason.FileNotReadable))
        assertEquals(ReasonText.Localized(R.string.reason_read_error), reasonText(FailureReason.ReadError))
    }

    @Test
    fun `reasons with detail pass it as format arguments`() {
        assertEquals(
            ReasonText.Localized(R.string.reason_download_already_running, listOf("gemma")),
            reasonText(FailureReason.DownloadAlreadyRunning("gemma")),
        )
        assertEquals(
            ReasonText.Localized(R.string.reason_insufficient_storage, listOf(2600L)),
            reasonText(FailureReason.InsufficientStorage(2600)),
        )
        assertEquals(ReasonText.Localized(R.string.reason_download_error, listOf(1008)), reasonText(FailureReason.DownloadError(1008)))
        assertEquals(
            ReasonText.Localized(R.string.reason_wrong_extension, listOf(".litertlm")),
            reasonText(FailureReason.WrongExtension(".litertlm")),
        )
    }

    @Test
    fun `system messages and a missing reason are shown as raw text`() {
        assertEquals(ReasonText.Raw("Access revoked"), reasonText(FailureReason.Raw("Access revoked")))
        assertEquals(ReasonText.Raw(""), reasonText(null))
    }
}
