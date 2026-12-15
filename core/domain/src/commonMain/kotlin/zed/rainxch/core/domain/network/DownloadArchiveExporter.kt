package zed.rainxch.core.domain.network

// Exports an already downloaded and verified local file into a platform-chosen destination
// (for example an Android SAF tree/document URI). The destination is never used as a download
// staging path: downloads finish in an app-controlled File directory first.
interface DownloadArchiveExporter {
    suspend fun exportCompletedDownload(
        sourceFilePath: String,
        destinationUri: String,
    ): Result<Unit>
}
