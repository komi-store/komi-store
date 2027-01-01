package zed.rainxch.tweaks.presentation

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import org.koin.core.context.GlobalContext

@Composable
actual fun rememberDownloadDirectoryPicker(onResult: (DownloadDirectoryPickResult) -> Unit): (DownloadDirectoryPickTarget) -> Unit {
    val context = LocalContext.current
    val archiveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val _ =
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    }
                onResult(DownloadDirectoryPickResult.ArchiveDestination(uri.toString()))
            }
        }

    return remember(archiveLauncher) {
        { target ->
            when (target) {
                // Android downloads stay in the app's own folder.
                DownloadDirectoryPickTarget.DownloadDirectory -> Unit

                DownloadDirectoryPickTarget.ArchiveDestination -> archiveLauncher.launch(null)
            }
        }
    }
}

@Suppress("UNUSED_PARAMETER")
actual fun archiveDocumentFor(
    destinationUri: String,
    fileName: String,
): String? = destinationUri

actual fun loadArchiveDestinationUri(): String? =
    appContext()
        ?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        ?.getString(KEY_ARCHIVE_DESTINATION, null)
        ?.takeIf { it.isNotBlank() }

actual fun saveArchiveDestinationUri(uri: String?) {
    val context = appContext() ?: return
    context
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        .edit {
            if (uri.isNullOrBlank()) {
                remove(KEY_ARCHIVE_DESTINATION)
            } else {
                putString(KEY_ARCHIVE_DESTINATION, uri)
            }
        }
}

private fun appContext(): Context? =
    runCatching {
        GlobalContext.get().get<Context>()
    }.getOrNull()

private const val PREFERENCES_NAME = "komi_download_settings"
private const val KEY_ARCHIVE_DESTINATION = "archive_destination_uri"
