package zed.rainxch.repopages.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_action
import zed.rainxch.githubstore.core.presentation.res.retry

@Composable
fun RepoPagesError(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    isAuthRequired: Boolean = false,
    onSignIn: (() -> Unit)? = null,
) {
    val colors = LocalPersonality.current.colors
    val useSignIn = isAuthRequired && onSignIn != null
    Box(
        modifier = modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            KomiText(
                text = message,
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            KomiButton(
                onClick = if (useSignIn) onSignIn else onRetry,
                label = stringResource(if (useSignIn) Res.string.gateway_auth_required_action else Res.string.retry),
                variant = if (useSignIn) KomiButtonVariant.Primary else KomiButtonVariant.Tonal,
            )
        }
    }
}
