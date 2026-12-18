package zed.rainxch.core.presentation.utils

import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_short
import zed.rainxch.githubstore.core.presentation.res.rate_limit_try_again

private const val ERROR_MILLIS_PER_SECOND = 1_000L
private const val ERROR_ROUND_UP_MILLIS = 999L

suspend fun Throwable.toUserMessage(fallback: StringResource): String {
    if (this is GatewayAccessDeniedException) {
        return when (val current = notice) {
            GatewayAccessNotice.AuthRequired -> {
                getString(Res.string.gateway_auth_required_message)
            }

            is GatewayAccessNotice.CooldownActive -> {
                val seconds = ((current.remainingMs + ERROR_ROUND_UP_MILLIS) / ERROR_MILLIS_PER_SECOND).toInt()
                if (seconds > 0) {
                    getString(Res.string.gateway_cooldown_active_message, seconds)
                } else {
                    getString(Res.string.gateway_cooldown_active_message_short)
                }
            }
        }
    }
    return userMessageResource(fallback)?.let { getString(it) } ?: message.orEmpty()
}

internal fun Throwable.userMessageResource(fallback: StringResource): StringResource? =
    when {
        this is RateLimitException -> {
            Res.string.rate_limit_try_again
        }

        this is GatewayAccessDeniedException -> {
            when (notice) {
                GatewayAccessNotice.AuthRequired -> Res.string.gateway_auth_required_message
                is GatewayAccessNotice.CooldownActive -> Res.string.gateway_cooldown_active_message_short
            }
        }

        message == null -> {
            fallback
        }

        else -> {
            null
        }
    }
