package com.pocketnode.server.models

/**
 * Why a model download or import did not work. The data layer yields only these values (never prose);
 * the UI maps each to a localized text. [Raw] carries a message from the system (e.g. `IOException.message`) unchanged.
 */
sealed interface FailureReason {
    /** The URL is not an https link to a model file. */
    data object OnlyHttpsModelLinks : FailureReason

    /** A download for model [id] is already running. */
    data class DownloadAlreadyRunning(val id: String) : FailureReason

    /** Less than the minimum free storage is available. */
    data object LowStorage : FailureReason

    /** The announced download size ([requiredMb] MB) does not fit into the free storage. */
    data class InsufficientStorage(val requiredMb: Long) : FailureReason

    /** The download was cancelled or aborted by the system. */
    data object DownloadCancelled : FailureReason

    /** The DownloadManager reported the error code [code]. */
    data class DownloadError(val code: Int) : FailureReason

    /** The partial file is gone after the download. */
    data object DownloadFileMissing : FailureReason

    /** The link delivered a web page instead of a model file. */
    data object LinkIsWebPage : FailureReason

    /** Renaming the finished download failed. */
    data object DownloadRenameFailed : FailureReason

    /** The imported file name does not end in [extension]. */
    data class WrongExtension(val extension: String) : FailureReason

    /** Renaming the imported file failed. */
    data object ImportRenameFailed : FailureReason

    /** The chosen file could not be opened. */
    data object FileNotReadable : FailureReason

    /** Reading failed without a message from the system. */
    data object ReadError : FailureReason

    /** A message from the system, shown as it is. */
    data class Raw(val text: String) : FailureReason
}

/** Thrown by the UI when the chosen file cannot be opened; mapped to [FailureReason.FileNotReadable]. */
class FileNotReadableException : java.io.IOException("File not readable")
