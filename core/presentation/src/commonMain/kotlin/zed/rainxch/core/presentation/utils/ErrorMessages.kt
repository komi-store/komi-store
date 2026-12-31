package zed.rainxch.core.presentation.utils

import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayFailure
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.installFailureReason
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.download_failed
import zed.rainxch.githubstore.core.presentation.res.download_file_damaged
import zed.rainxch.githubstore.core.presentation.res.download_file_gone
import zed.rainxch.githubstore.core.presentation.res.download_file_gone_sign_in
import zed.rainxch.githubstore.core.presentation.res.download_mirror_failed
import zed.rainxch.githubstore.core.presentation.res.error_state_subtitle_offline
import zed.rainxch.githubstore.core.presentation.res.gateway_auth_required_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_host
import zed.rainxch.githubstore.core.presentation.res.gateway_cooldown_active_message_short
import zed.rainxch.githubstore.core.presentation.res.install_failed_storage
import zed.rainxch.githubstore.core.presentation.res.rate_limit_try_again
import zed.rainxch.githubstore.core.presentation.res.reviews_error_network
import java.io.IOException

private const val ERROR_MILLIS_PER_SECOND = 1_000L
private const val ERROR_ROUND_UP_MILLIS = 999L
private const val MAX_CAUSE_DEPTH = 6

private val IO_ERROR_CLASS_NAMES =
    setOf(
        "IOException",
        "UnknownHostException",
        "ConnectException",
        "SocketTimeoutException",
        "SocketException",
        "EOFException",
        "UnresolvedAddressException",
        "HttpRequestTimeoutException",
        "ConnectTimeoutException",
        "ClosedReceiveChannelException",
    )

suspend fun Throwable.toUserMessage(fallback: StringResource): String {
    if (this is GatewayAccessDeniedException) {
        return when (val current = notice) {
            GatewayAccessNotice.AuthRequired -> {
                getString(Res.string.gateway_auth_required_message)
            }

            is GatewayAccessNotice.CooldownActive -> {
                current.toCountdownMessage() ?: getString(Res.string.gateway_cooldown_active_message_short)
            }
        }
    }
    return userMessageResource(fallback)?.let { getString(it) } ?: message.orEmpty()
}

internal fun Throwable.userMessageResource(fallback: StringResource): StringResource? {
    val rawMessage = message
    return when {
        this is RateLimitException -> {
            Res.string.rate_limit_try_again
        }

        this is GatewayAccessDeniedException -> {
            notice.toMessageResource()
        }

        this is GatewayFailure -> {
            failureCode.toMessageResource(offline = Res.string.error_state_subtitle_offline, fallback = fallback)
        }

        rawMessage == null -> {
            fallback
        }

        rawMessage.contains("anonDirectRestricted") -> {
            Res.string.gateway_auth_required_message
        }

        rawMessage.contains("cooldownActive") -> {
            Res.string.gateway_cooldown_active_message_short
        }

        rawMessage.contains("offlineSuspended") || rawMessage.contains("hostSuspended") -> {
            Res.string.error_state_subtitle_offline
        }

        rawMessage.contains("resourceStuck") ||
            rawMessage.contains("sceneNotVisible") ||
            rawMessage.contains("Gateway refused") -> {
            fallback
        }

        isNetworkIoFailure() -> {
            Res.string.error_state_subtitle_offline
        }

        else -> {
            null
        }
    }
}

// Unlike toUserMessage, never shows the exception's own text, so log it at the call site.
suspend fun Throwable.toLoadErrorMessage(fallback: StringResource): String {
    if (this is GatewayAccessDeniedException) {
        val current = notice
        if (current is GatewayAccessNotice.CooldownActive) {
            current.toCountdownMessage()?.let { return it }
        }
    }
    return getString(loadErrorResource(fallback))
}

internal fun Throwable.loadErrorResource(fallback: StringResource): StringResource {
    val rawMessage = message
    return when {
        this is RateLimitException -> {
            Res.string.rate_limit_try_again
        }

        this is GatewayAccessDeniedException -> {
            notice.toMessageResource()
        }

        this is GatewayFailure -> {
            failureCode.toMessageResource(offline = Res.string.reviews_error_network, fallback = fallback)
        }

        this is InstallFailedException -> {
            installFailureReason.messageResource
        }

        rawMessage != null && rawMessage.contains("anonDirectRestricted") -> {
            Res.string.gateway_auth_required_message
        }

        rawMessage != null && rawMessage.contains("cooldownActive") -> {
            Res.string.gateway_cooldown_active_message_short
        }

        rawMessage != null && (rawMessage.contains("offlineSuspended") || rawMessage.contains("hostSuspended")) -> {
            Res.string.reviews_error_network
        }

        this is IOException || isNetworkIoFailure() -> {
            Res.string.reviews_error_network
        }

        else -> {
            fallback
        }
    }
}

fun FailureCode?.downloadFailureResource(): StringResource =
    when (this) {
        FailureCode.AuthRequired -> Res.string.download_file_gone_sign_in
        FailureCode.AssetExpired -> Res.string.download_file_gone
        FailureCode.MirrorFailed -> Res.string.download_mirror_failed
        FailureCode.ChecksumMismatch -> Res.string.download_file_damaged
        FailureCode.NetworkUnreachable -> Res.string.reviews_error_network
        FailureCode.CooldownActive -> Res.string.gateway_cooldown_active_message_short
        FailureCode.InsufficientStorage -> Res.string.install_failed_storage
        else -> Res.string.download_failed
    }

private suspend fun GatewayAccessNotice.CooldownActive.toCountdownMessage(): String? {
    val seconds = ((remainingMs + ERROR_ROUND_UP_MILLIS) / ERROR_MILLIS_PER_SECOND).toInt()
    val pausedHost = host
    return when {
        seconds <= 0 -> null
        pausedHost != null -> getString(Res.string.gateway_cooldown_active_message_host, pausedHost, seconds)
        else -> getString(Res.string.gateway_cooldown_active_message, seconds)
    }
}

private fun GatewayAccessNotice.toMessageResource(): StringResource =
    when (this) {
        GatewayAccessNotice.AuthRequired -> Res.string.gateway_auth_required_message
        is GatewayAccessNotice.CooldownActive -> Res.string.gateway_cooldown_active_message_short
    }

private fun FailureCode.toMessageResource(
    offline: StringResource,
    fallback: StringResource,
): StringResource =
    when (this) {
        FailureCode.AuthRequired -> Res.string.gateway_auth_required_message

        FailureCode.CooldownActive -> Res.string.gateway_cooldown_active_message_short

        FailureCode.NetworkUnreachable -> offline

        FailureCode.TargetNotFound,
        FailureCode.AssetExpired,
        FailureCode.MirrorFailed,
        FailureCode.ChecksumMismatch,
        FailureCode.ResourceStuck,
        FailureCode.InsufficientStorage,
        FailureCode.Unexpected,
        -> fallback
    }

private fun Throwable.isNetworkIoFailure(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        val name = current::class.simpleName
        if (name != null && name in IO_ERROR_CLASS_NAMES) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}
