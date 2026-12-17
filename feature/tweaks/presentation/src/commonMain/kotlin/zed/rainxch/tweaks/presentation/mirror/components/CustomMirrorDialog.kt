package zed.rainxch.tweaks.presentation.mirror.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.inputs.KomiTextField
import zed.rainxch.core.presentation.components.overlays.KomiDialog
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cancel
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_clear
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_dialog_hint
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_dialog_title
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_save

@Composable
fun CustomMirrorDialog(
    draft: String,
    error: StringResource?,
    onDraftChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    showClear: Boolean = false,
    onClear: (() -> Unit)? = null,
) {
    KomiDialog(
        onDismissRequest = onDismiss,
        title = { KomiText(stringResource(Res.string.mirror_custom_dialog_title), role = KomiTextRole.CardTitle) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                KomiTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    placeholder = stringResource(Res.string.mirror_custom_dialog_hint),
                    error = error?.let { stringResource(it) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            KomiButton(
                onClick = onConfirm,
                label = stringResource(Res.string.mirror_custom_save),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
                enabled = draft.isNotBlank() && error == null,
            )
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showClear && onClear != null) {
                    KomiButton(
                        onClick = onClear,
                        label = stringResource(Res.string.mirror_custom_clear),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                }
                KomiButton(
                    onClick = onDismiss,
                    label = stringResource(Res.string.cancel),
                    variant = KomiButtonVariant.Text,
                    size = KomiButtonSize.Sm,
                )
            }
        },
    )
}
