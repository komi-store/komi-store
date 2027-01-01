package zed.rainxch.apps.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.apps.presentation.AppsAction
import zed.rainxch.apps.presentation.AppsViewModel
import zed.rainxch.apps.presentation.model.InstalledAppUi
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.overlays.KomiSheet
import zed.rainxch.core.presentation.components.overlays.KomiSheetPlacement
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cancel
import zed.rainxch.githubstore.core.presentation.res.confirm_discard_pending_message
import zed.rainxch.githubstore.core.presentation.res.confirm_discard_pending_title
import zed.rainxch.githubstore.core.presentation.res.confirm_discard_staged_update_message
import zed.rainxch.githubstore.core.presentation.res.confirm_discard_staged_update_title
import zed.rainxch.githubstore.core.presentation.res.discard_pending_install
import zed.rainxch.githubstore.core.presentation.res.discard_staged_update

@Composable
fun PendingDiscardSheet(
    app: InstalledAppUi,
    onAction: (AppsAction) -> Unit,
) {
    val stagedUpdate = app.isReallyInstalled
    val confirmLabel =
        stringResource(if (stagedUpdate) Res.string.discard_staged_update else Res.string.discard_pending_install)
    val title =
        stringResource(
            if (stagedUpdate) {
                Res.string.confirm_discard_staged_update_title
            } else {
                Res.string.confirm_discard_pending_title
            },
        )
    val message =
        if (stagedUpdate) {
            stringResource(Res.string.confirm_discard_staged_update_message, app.appName)
        } else {
            stringResource(Res.string.confirm_discard_pending_message, app.appName)
        }
    val cancelLabel = stringResource(Res.string.cancel)
    KomiSheet(
        onDismiss = {
            onAction(AppsAction.OnDismissDiscardPendingDialog)
        },
        placement = KomiSheetPlacement.Center,
        title = title,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KomiButton(
                    onClick = {
                        onAction(AppsAction.OnDismissDiscardPendingDialog)
                    },
                    label = cancelLabel,
                    variant = KomiButtonVariant.Text,
                )
                KomiButton(
                    onClick = {
                        onAction(AppsAction.OnConfirmDiscardPendingInstall(app))
                    },
                    label = confirmLabel,
                    variant = KomiButtonVariant.Destructive,
                )
            }
        },
    ) {
        KomiText(
            text = message,
            role = KomiTextRole.Body,
        )
    }
}
