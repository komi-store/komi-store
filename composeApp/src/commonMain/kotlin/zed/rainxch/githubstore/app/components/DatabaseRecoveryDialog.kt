package zed.rainxch.githubstore.app.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.overlays.KomiDialog
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.database_recovery_backup_path
import zed.rainxch.githubstore.core.presentation.res.database_recovery_dismiss
import zed.rainxch.githubstore.core.presentation.res.database_recovery_dropped_tables
import zed.rainxch.githubstore.core.presentation.res.database_recovery_message
import zed.rainxch.githubstore.core.presentation.res.database_recovery_recreated
import zed.rainxch.githubstore.core.presentation.res.database_recovery_title

@Composable
fun DatabaseRecoveryDialog(
    notice: DatabaseRecoverySource.Notice,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    KomiDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        icon = {
            KomiIcon(
                imageVector = Icons.Rounded.Storage,
                contentDescription = null,
                tint = colors.primary,
            )
        },
        title = {
            KomiText(
                text = stringResource(Res.string.database_recovery_title),
                role = KomiTextRole.CardTitle,
                color = colors.onSurface,
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (notice.wasRecreated) {
                    KomiText(
                        text = stringResource(Res.string.database_recovery_recreated, notice.fromVersion),
                        role = KomiTextRole.Body,
                        color = colors.error,
                    )
                } else {
                    KomiText(
                        text = stringResource(Res.string.database_recovery_message, notice.fromVersion),
                        role = KomiTextRole.Body,
                        color = colors.outline,
                    )

                    if (notice.droppedTables.isNotEmpty()) {
                        KomiText(
                            text =
                                stringResource(
                                    Res.string.database_recovery_dropped_tables,
                                    notice.droppedTables.joinToString(", "),
                                ),
                            role = KomiTextRole.Body,
                            color = colors.error,
                        )
                    }
                }

                KomiText(
                    text = stringResource(Res.string.database_recovery_backup_path, notice.backupPath),
                    modifier = Modifier.fillMaxWidth(),
                    role = KomiTextRole.Body,
                    color = colors.onSurface,
                )
            }
        },
        confirmButton = {
            KomiButton(
                onClick = onDismiss,
                label = stringResource(Res.string.database_recovery_dismiss),
                variant = KomiButtonVariant.Primary,
                size = KomiButtonSize.Sm,
            )
        },
    )
}
