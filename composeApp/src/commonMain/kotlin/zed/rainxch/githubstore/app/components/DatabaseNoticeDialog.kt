package zed.rainxch.githubstore.app.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.system.DatabaseRecoverySource.Outcome
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.overlays.KomiDialog
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.icons.filled.Restore
import zed.rainxch.core.presentation.icons.filled.WarningAmber
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.githubstore.core.presentation.res.*

@Composable
fun DatabaseNoticeDialog(
    outcome: Outcome,
    backupPath: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val isRestored = outcome == Outcome.RESTORED
    KomiDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        icon = {
            KomiIcon(
                imageVector = if (isRestored) Icons.Default.Restore else Icons.Default.WarningAmber,
                contentDescription = null,
                tint = if (isRestored) colors.primary else colors.error,
            )
        },
        title = {
            KomiText(
                text = stringResource(outcome.title()),
                role = KomiTextRole.CardTitle,
                color = colors.onSurface,
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KomiText(
                    text = stringResource(outcome.message()),
                    role = KomiTextRole.Body,
                    color = colors.onSurfaceVariant,
                )

                if (backupPath != null) {
                    SelectionContainer {
                        KomiText(
                            text = stringResource(Res.string.database_backup_path, backupPath),
                            role = KomiTextRole.Caption,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            KomiButton(
                onClick = onDismiss,
                label = stringResource(Res.string.rate_limit_ok),
                variant = KomiButtonVariant.Primary,
                size = KomiButtonSize.Sm,
            )
        },
    )
}

private fun Outcome.title(): StringResource =
    when (this) {
        Outcome.RESTORED -> Res.string.database_restored_title
        Outcome.PARTLY_RESTORED -> Res.string.database_partly_restored_title
        Outcome.STARTED_EMPTY -> Res.string.database_started_empty_title
        Outcome.UNAVAILABLE -> Res.string.database_unavailable_title
    }

private fun Outcome.message(): StringResource =
    when (this) {
        Outcome.RESTORED -> Res.string.database_restored_message
        Outcome.PARTLY_RESTORED -> Res.string.database_partly_restored_message
        Outcome.STARTED_EMPTY -> Res.string.database_started_empty_message
        Outcome.UNAVAILABLE -> Res.string.database_unavailable_message
    }
