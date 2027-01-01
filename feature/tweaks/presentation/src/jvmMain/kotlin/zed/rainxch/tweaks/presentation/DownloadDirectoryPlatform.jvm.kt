package zed.rainxch.tweaks.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.io.File
import java.net.URI
import java.util.prefs.Preferences
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

@Composable
actual fun rememberDownloadDirectoryPicker(onResult: (DownloadDirectoryPickResult) -> Unit): (DownloadDirectoryPickTarget) -> Unit =
    remember(onResult) {
        { target ->
            SwingUtilities.invokeLater {
                val chooser =
                    JFileChooser().apply {
                        dialogTitle = "Choose folder"
                        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                    }
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    val path = chooser.selectedFile?.absolutePath ?: return@invokeLater
                    onResult(
                        when (target) {
                            DownloadDirectoryPickTarget.DownloadDirectory -> {
                                DownloadDirectoryPickResult.LocalDirectory(path)
                            }

                            DownloadDirectoryPickTarget.ArchiveDestination -> {
                                DownloadDirectoryPickResult.ArchiveDestination(path)
                            }
                        },
                    )
                }
            }
        }
    }

@Suppress("ReturnCount")
actual fun archiveDocumentFor(
    destinationUri: String,
    fileName: String,
): String? {
    val directory =
        if (destinationUri.contains("://")) {
            val uri = runCatching { URI(destinationUri) }.getOrNull() ?: return null
            if (!uri.scheme.equals("file", ignoreCase = true)) return null
            uri.path?.let(::File)
        } else {
            File(destinationUri)
        } ?: return null
    return File(directory, fileName).absolutePath
}

actual fun loadArchiveDestinationUri(): String? =
    runCatching { Preferences.userRoot().node("komi").get("archive_destination_uri", null) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }

actual fun saveArchiveDestinationUri(uri: String?) {
    val _ =
        runCatching {
            val prefs = Preferences.userRoot().node("komi")
            if (uri.isNullOrBlank()) {
                prefs.remove("archive_destination_uri")
            } else {
                prefs.put("archive_destination_uri", uri)
            }
        }
}
