package zed.rainxch.tweaks.presentation

import androidx.compose.runtime.Composable

enum class DownloadDirectoryPickTarget {
    DownloadDirectory,
    ArchiveDestination,
}

sealed interface DownloadDirectoryPickResult {
    data class LocalDirectory(
        val path: String,
    ) : DownloadDirectoryPickResult

    data class ArchiveDestination(
        val uri: String,
    ) : DownloadDirectoryPickResult
}

@Composable
expect fun rememberDownloadDirectoryPicker(onResult: (DownloadDirectoryPickResult) -> Unit): (DownloadDirectoryPickTarget) -> Unit

expect fun archiveDocumentFor(
    destinationUri: String,
    fileName: String,
): String?

expect fun loadArchiveDestinationUri(): String?

expect fun saveArchiveDestinationUri(uri: String?)

enum class DownloadDirectoryError {
    InvalidDirectory,
    NotWritable,
    SaveFailed,
    InvalidArchiveDestination,
    ArchiveExportFailed,
    NoCompletedDownloads,
}
