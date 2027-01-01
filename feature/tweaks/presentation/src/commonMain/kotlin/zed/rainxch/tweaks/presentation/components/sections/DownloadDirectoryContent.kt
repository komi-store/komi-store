package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.isAndroid
import zed.rainxch.core.domain.network.DownloadDirectoryStatus
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.tweaks.presentation.DownloadDirectoryError
import zed.rainxch.tweaks.presentation.DownloadDirectoryPickResult
import zed.rainxch.tweaks.presentation.DownloadDirectoryPickTarget
import zed.rainxch.tweaks.presentation.TweaksAction
import zed.rainxch.tweaks.presentation.TweaksState
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup
import zed.rainxch.tweaks.presentation.components.shell.SettingsRow
import zed.rainxch.tweaks.presentation.rememberDownloadDirectoryPicker
import zed.rainxch.tweaks.presentation.res.*
import java.net.URLDecoder

@Composable
fun DownloadDirectoryContent(
    state: TweaksState,
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val picker =
        rememberDownloadDirectoryPicker { result ->
            when (result) {
                is DownloadDirectoryPickResult.LocalDirectory -> {
                    onAction(TweaksAction.OnDownloadDirectoryPicked(result.path))
                }

                is DownloadDirectoryPickResult.ArchiveDestination -> {
                    onAction(TweaksAction.OnArchiveDestinationPicked(result.uri))
                }
            }
        }
    val status = state.downloadDirectoryStatus
    val colors = LocalPersonality.current.colors
    val errorText = downloadDirectoryErrorText(state.downloadDirectoryError)
    // Android has no folder to choose, so the row only appears when the app had to leave its usual folder.
    val showDownloadFolder = !isAndroid() || status.isInternalFallbackActive

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showDownloadFolder) {
            SettingsGroup {
                SettingsRow(
                    title = stringResource(Res.string.tweaks_download_directory_title),
                    subtitle = downloadDirectorySubtitle(status),
                    last = true,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.isInternalFallbackActive) {
                    KomiButton(
                        onClick = { onAction(TweaksAction.OnExitInternalDownloadFallback) },
                        label = stringResource(Res.string.tweaks_download_directory_exit_fallback),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                        enabled = !state.isSavingDownloadDirectory,
                    )
                } else {
                    KomiButton(
                        onClick = { picker(DownloadDirectoryPickTarget.DownloadDirectory) },
                        label = stringResource(Res.string.tweaks_download_directory_choose),
                        variant = KomiButtonVariant.Tonal,
                        size = KomiButtonSize.Sm,
                        enabled = !state.isSavingDownloadDirectory,
                    )
                    KomiButton(
                        onClick = { onAction(TweaksAction.OnResetDownloadDirectory) },
                        label = stringResource(Res.string.tweaks_download_directory_reset),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                        enabled =
                            !state.isSavingDownloadDirectory &&
                                (status.configuredDirectory != null || status.isCustomDirectory),
                    )
                }
            }
        }
        if (errorText != null) {
            KomiText(
                text = errorText,
                role = KomiTextRole.Caption,
                color = colors.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        if (isAndroid()) {
            SettingsGroup {
                SettingsRow(
                    title = stringResource(Res.string.tweaks_archive_destination_title),
                    subtitle =
                        state.archiveDestinationUri?.let {
                            stringResource(Res.string.tweaks_archive_destination_selected, archiveFolderLabel(it))
                        } ?: stringResource(Res.string.tweaks_archive_destination_none),
                    last = true,
                )
            }
            KomiText(
                text = stringResource(Res.string.tweaks_archive_destination_body),
                role = KomiTextRole.Caption,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KomiButton(
                    onClick = { picker(DownloadDirectoryPickTarget.ArchiveDestination) },
                    label = stringResource(Res.string.tweaks_archive_destination_choose),
                    variant = KomiButtonVariant.Tonal,
                    size = KomiButtonSize.Sm,
                    enabled = !state.isExportingArchive,
                )
                if (state.archiveDestinationUri != null) {
                    KomiButton(
                        onClick = { onAction(TweaksAction.OnExportCompletedDownloads) },
                        label =
                            stringResource(
                                if (state.isExportingArchive) {
                                    Res.string.tweaks_archive_destination_exporting
                                } else {
                                    Res.string.tweaks_archive_destination_export
                                },
                            ),
                        variant = KomiButtonVariant.Primary,
                        size = KomiButtonSize.Sm,
                        enabled = !state.isExportingArchive,
                    )
                    KomiButton(
                        onClick = { onAction(TweaksAction.OnClearArchiveDestination) },
                        label = stringResource(Res.string.tweaks_archive_destination_clear),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                        enabled = !state.isExportingArchive,
                    )
                }
            }
        }
    }
}

// The system picker returns an address like content://.../tree/primary%3ADownload%2FKomi.
internal fun archiveFolderLabel(uri: String): String {
    val encoded = uri.substringAfterLast('/')
    val folder = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
    return folder.substringAfter(':').ifEmpty { folder }
}

@Composable
private fun downloadDirectorySubtitle(status: DownloadDirectoryStatus): String {
    val parts =
        buildList {
            status.effectiveDirectory?.takeIf { it.isNotBlank() }?.let {
                add(stringResource(Res.string.tweaks_download_directory_effective, it))
            }
            status.configuredDirectory?.takeIf { it.isNotBlank() }?.let {
                add(stringResource(Res.string.tweaks_download_directory_configured, it))
            }
            add(
                stringResource(
                    when {
                        status.isInternalFallbackActive -> Res.string.tweaks_download_directory_internal_fallback
                        status.isCustomDirectory -> Res.string.tweaks_download_directory_custom
                        else -> Res.string.tweaks_download_directory_default
                    },
                ),
            )
            status.fallbackReason?.takeIf { it.isNotBlank() }?.let {
                add(stringResource(Res.string.tweaks_download_directory_fallback_reason, it))
            }
        }
    return parts.joinToString("\n")
}

@Composable
private fun downloadDirectoryErrorText(error: DownloadDirectoryError?): String? =
    when (error) {
        null -> {
            null
        }

        DownloadDirectoryError.InvalidDirectory -> {
            stringResource(Res.string.tweaks_download_directory_invalid)
        }

        DownloadDirectoryError.NotWritable -> {
            stringResource(Res.string.tweaks_download_directory_not_writable)
        }

        DownloadDirectoryError.SaveFailed -> {
            stringResource(Res.string.tweaks_download_directory_save_failed)
        }

        DownloadDirectoryError.InvalidArchiveDestination -> {
            stringResource(Res.string.tweaks_archive_destination_invalid)
        }

        DownloadDirectoryError.ArchiveExportFailed -> {
            stringResource(Res.string.tweaks_archive_destination_export_failed)
        }

        DownloadDirectoryError.NoCompletedDownloads -> {
            stringResource(Res.string.tweaks_archive_destination_no_downloads)
        }
    }
