package zed.rainxch.core.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.surfaces.KomiSurface
import zed.rainxch.core.presentation.components.surfaces.KomiSurfaceElevation
import zed.rainxch.core.presentation.components.surfaces.KomiSurfacePaper
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.model.GatewayAccessNoticeUi
import zed.rainxch.core.presentation.spacing.Spacing
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_action
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_message
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_title
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_host
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_short
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_title
import zed.rainxch.githubstore.core.presentation.res.gateway_escape_connection_settings
import zed.rainxch.githubstore.core.presentation.res.gateway_notice_retry

private const val NOTICE_MILLIS_PER_SECOND = 1_000L
private const val NOTICE_ROUND_UP_MILLIS = 999L

@Composable
fun GatewayAccessNoticeBanner(
    notice: GatewayAccessNoticeUi,
    modifier: Modifier = Modifier,
    onSignInClick: (() -> Unit)? = null,
    onRetryClick: (() -> Unit)? = null,
    onOpenRoutingSettingsClick: (() -> Unit)? = null,
) {
    var remainingSeconds by remember(notice) {
        mutableIntStateOf(initialCooldownSeconds(notice))
    }

    LaunchedEffect(notice) {
        if (notice is GatewayAccessNoticeUi.CooldownActive) {
            while (remainingSeconds > 0) {
                delay(NOTICE_MILLIS_PER_SECOND)
                remainingSeconds = (remainingSeconds - 1).coerceAtLeast(0)
            }
        }
    }

    val (title, message) = resolveNoticeText(notice, remainingSeconds)

    KomiSurface(
        modifier = modifier.fillMaxWidth(),
        elevation = KomiSurfaceElevation.Card,
        paper = KomiSurfacePaper.Tinted,
        contentPadding = PaddingValues(Spacing.md),
    ) {
        if (onOpenRoutingSettingsClick != null) {
            // Stacked layout prevents narrow screens and long translations from crushing the body text.
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                NoticeCopyColumn(
                    title = title,
                    message = message,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KomiButton(
                        onClick = onOpenRoutingSettingsClick,
                        label = stringResource(Res.string.gateway_escape_connection_settings),
                        variant = KomiButtonVariant.Outline,
                        size = KomiButtonSize.Sm,
                        enabled = true,
                    )
                    GatewayNoticeActionButton(
                        notice = notice,
                        remainingSeconds = remainingSeconds,
                        onSignInClick = onSignInClick,
                        onRetryClick = onRetryClick,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            ) {
                NoticeCopyColumn(
                    title = title,
                    message = message,
                    modifier = Modifier.weight(1f),
                )
                GatewayNoticeActionButton(
                    notice = notice,
                    remainingSeconds = remainingSeconds,
                    onSignInClick = onSignInClick,
                    onRetryClick = onRetryClick,
                )
            }
        }
    }
}

// The notice as one text, for a list that could not load because of it.
@Composable
fun gatewayAccessNoticeMessage(notice: GatewayAccessNoticeUi): String = resolveNoticeText(notice, remainingSeconds = 0).second

@Composable
private fun NoticeCopyColumn(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        KomiText(
            text = title,
            role = KomiTextRole.CardTitle,
            color = colors.onSurface,
        )
        KomiText(
            text = message,
            role = KomiTextRole.Body,
            color = colors.onSurfaceVariant,
        )
    }
}

private fun initialCooldownSeconds(notice: GatewayAccessNoticeUi): Int =
    when (notice) {
        GatewayAccessNoticeUi.AuthRequired -> {
            0
        }

        is GatewayAccessNoticeUi.CooldownActive -> {
            ((notice.remainingMs + NOTICE_ROUND_UP_MILLIS) / NOTICE_MILLIS_PER_SECOND)
                .toInt()
                .coerceAtLeast(0)
        }
    }

@Composable
private fun resolveNoticeText(
    notice: GatewayAccessNoticeUi,
    remainingSeconds: Int,
): Pair<String, String> =
    when (notice) {
        GatewayAccessNoticeUi.AuthRequired -> {
            stringResource(Res.string.gateway_auth_required_title) to
                stringResource(Res.string.gateway_auth_required_message)
        }

        is GatewayAccessNoticeUi.CooldownActive -> {
            val host = notice.host
            val body =
                when {
                    remainingSeconds <= 0 -> stringResource(Res.string.gateway_cooldown_active_message_short)
                    host != null -> stringResource(Res.string.gateway_cooldown_active_message_host, host, remainingSeconds)
                    else -> stringResource(Res.string.gateway_cooldown_active_message, remainingSeconds)
                }
            stringResource(Res.string.gateway_cooldown_active_title) to body
        }
    }

@Composable
private fun GatewayNoticeActionButton(
    notice: GatewayAccessNoticeUi,
    remainingSeconds: Int,
    onSignInClick: (() -> Unit)?,
    onRetryClick: (() -> Unit)?,
) {
    when (notice) {
        GatewayAccessNoticeUi.AuthRequired -> {
            if (onSignInClick != null) {
                KomiButton(
                    onClick = onSignInClick,
                    label = stringResource(Res.string.gateway_auth_required_action),
                    variant = KomiButtonVariant.Primary,
                    size = KomiButtonSize.Sm,
                )
            } else if (onRetryClick != null) {
                KomiButton(
                    onClick = onRetryClick,
                    label = stringResource(Res.string.gateway_notice_retry),
                    variant = KomiButtonVariant.Outline,
                    size = KomiButtonSize.Sm,
                )
            }
        }

        is GatewayAccessNoticeUi.CooldownActive -> {
            if (onRetryClick != null) {
                KomiButton(
                    onClick = onRetryClick,
                    label = stringResource(Res.string.gateway_notice_retry),
                    variant = KomiButtonVariant.Outline,
                    size = KomiButtonSize.Sm,
                    enabled = remainingSeconds == 0,
                )
            }
        }
    }
}
