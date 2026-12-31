package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import zed.rainxch.core.presentation.icons.outlined.DeleteOutline
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_download_dir_default
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_download_dir_pick
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_download_dir_reset
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_download_dir_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_download_dir_unavailable
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_downloaded_apks_clear
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_downloaded_apks_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_empty_size
import zed.rainxch.githubstore.core.presentation.res.tweaks_storage_using_label
import zed.rainxch.tweaks.presentation.TweaksAction
import zed.rainxch.tweaks.presentation.TweaksState
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup
import zed.rainxch.tweaks.presentation.components.shell.SettingsRow

@Composable
fun storageSectionContent(
    state: TweaksState,
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val emptySize = stringResource(Res.string.tweaks_storage_empty_size)
    val sizeDisplay = state.cacheSize.ifBlank { emptySize }
    val isEmpty = sizeDisplay == emptySize

    Column(modifier = modifier) {
        SettingsGroup {
            if (state.canPickDownloadDirectory) {
                val folder = state.downloadDirectory
                SettingsRow(
                    title = stringResource(Res.string.tweaks_storage_download_dir_title),
                    subtitle =
                        when {
                            folder == null -> {
                                stringResource(Res.string.tweaks_storage_download_dir_default)
                            }

                            state.isDownloadDirectoryUnavailable -> {
                                stringResource(Res.string.tweaks_storage_download_dir_unavailable, folder)
                            }

                            else -> {
                                folder
                            }
                        },
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KomiButton(
                                onClick = { onAction(TweaksAction.OnPickDownloadDirectory) },
                                label = stringResource(Res.string.tweaks_storage_download_dir_pick),
                                variant = KomiButtonVariant.Outline,
                                size = KomiButtonSize.Sm,
                            )
                            if (folder != null) {
                                KomiButton(
                                    onClick = { onAction(TweaksAction.OnResetDownloadDirectory) },
                                    label = stringResource(Res.string.tweaks_storage_download_dir_reset),
                                    variant = KomiButtonVariant.Text,
                                    size = KomiButtonSize.Sm,
                                )
                            }
                        }
                    },
                )
            }
            SettingsRow(
                title = stringResource(Res.string.tweaks_storage_downloaded_apks_title),
                subtitle = stringResource(Res.string.tweaks_storage_using_label, sizeDisplay),
                last = true,
                trailing = {
                    KomiButton(
                        onClick = { onAction(TweaksAction.OnClearCacheClick) },
                        label = stringResource(Res.string.tweaks_storage_downloaded_apks_clear),
                        variant = KomiButtonVariant.Destructive,
                        size = KomiButtonSize.Sm,
                        enabled = !isEmpty,
                        leadingIcon = Icons.Outlined.DeleteOutline,
                    )
                },
            )
        }
        DownloadDirectoryContent(
            state = state,
            onAction = onAction,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}
