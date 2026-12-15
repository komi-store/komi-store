package zed.rainxch.tweaks.presentation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.tweaks.presentation.res.tweaks_download_directory_android_external
import zed.rainxch.tweaks.presentation.res.tweaks_download_directory_android_internal
import zed.rainxch.tweaks.presentation.res.tweaks_download_directory_picker_cancel
import zed.rainxch.tweaks.presentation.res.tweaks_download_directory_picker_title
import java.io.File
import zed.rainxch.tweaks.presentation.res.Res as TweaksRes

private object AndroidDownloadDirectoryContext {
    var applicationContext: Context? = null
}

@Composable
actual fun rememberDownloadDirectoryPicker(onResult: (DownloadDirectoryPickResult) -> Unit): (DownloadDirectoryPickTarget) -> Unit {
    val context = LocalContext.current
    AndroidDownloadDirectoryContext.applicationContext = context.applicationContext
    var showFolderChooser by remember { mutableStateOf(false) }
    val archiveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                onResult(DownloadDirectoryPickResult.ArchiveDestination(uri.toString()))
            }
        }

    if (showFolderChooser) {
        val externalCustom =
            context
                .getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?.let { File(it, "custom").absolutePath }
        val internalCustom = File(context.filesDir, "downloads/custom").absolutePath
        AlertDialog(
            onDismissRequest = { showFolderChooser = false },
            title = {
                KomiText(text = stringResource(TweaksRes.string.tweaks_download_directory_picker_title))
            },
            text = {
                androidx.compose.foundation.layout.Column {
                    if (externalCustom != null) {
                        KomiButton(
                            onClick = {
                                showFolderChooser = false
                                onResult(DownloadDirectoryPickResult.LocalDirectory(externalCustom))
                            },
                            label = stringResource(TweaksRes.string.tweaks_download_directory_android_external),
                            variant = KomiButtonVariant.Text,
                        )
                    }
                    KomiButton(
                        onClick = {
                            showFolderChooser = false
                            onResult(DownloadDirectoryPickResult.LocalDirectory(internalCustom))
                        },
                        label = stringResource(TweaksRes.string.tweaks_download_directory_android_internal),
                        variant = KomiButtonVariant.Text,
                    )
                }
            },
            confirmButton = {
                KomiButton(
                    onClick = { showFolderChooser = false },
                    label = stringResource(TweaksRes.string.tweaks_download_directory_picker_cancel),
                    variant = KomiButtonVariant.Text,
                )
            },
        )
    }

    return remember(archiveLauncher) {
        { target ->
            when (target) {
                DownloadDirectoryPickTarget.DownloadDirectory -> showFolderChooser = true
                DownloadDirectoryPickTarget.ArchiveDestination -> archiveLauncher.launch(null)
            }
        }
    }
}

@Suppress("ReturnCount")
actual fun archiveDocumentFor(
    destinationUri: String,
    fileName: String,
): String? {
    val context = AndroidDownloadDirectoryContext.applicationContext ?: return null
    val treeUri = runCatching { Uri.parse(destinationUri) }.getOrNull() ?: return null
    return runCatching {
        val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        DocumentsContract
            .createDocument(
                context.contentResolver,
                parentDocumentUri,
                "application/vnd.android.package-archive",
                fileName,
            )?.toString()
    }.getOrNull()
}

actual fun loadArchiveDestinationUri(): String? =
    AndroidDownloadDirectoryContext.applicationContext
        ?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        ?.getString(KEY_ARCHIVE_DESTINATION, null)
        ?.takeIf { it.isNotBlank() }

actual fun saveArchiveDestinationUri(uri: String?) {
    val context = AndroidDownloadDirectoryContext.applicationContext ?: return
    context
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        .edit()
        .apply {
            if (uri.isNullOrBlank()) {
                remove(KEY_ARCHIVE_DESTINATION)
            } else {
                putString(KEY_ARCHIVE_DESTINATION, uri)
            }
        }.apply()
}

private const val PREFERENCES_NAME = "komi_download_settings"
private const val KEY_ARCHIVE_DESTINATION = "archive_destination_uri"
