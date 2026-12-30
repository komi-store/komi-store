package zed.rainxch.core.presentation.utils

import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.rate_limit_try_again
import zed.rainxch.githubstore.core.presentation.res.reviews_error_network
import java.io.IOException

suspend fun Throwable.toUserMessage(fallback: StringResource): String =
    userMessageResource(fallback)?.let { getString(it) } ?: message.orEmpty()

internal fun Throwable.userMessageResource(fallback: StringResource): StringResource? =
    when {
        this is RateLimitException -> Res.string.rate_limit_try_again
        message == null -> fallback
        else -> null
    }

// Unlike toUserMessage, never shows the exception's own text, so log it at the call site.
suspend fun Throwable.toLoadErrorMessage(fallback: StringResource): String = getString(loadErrorResource(fallback))

internal fun Throwable.loadErrorResource(fallback: StringResource): StringResource =
    when (this) {
        is RateLimitException -> Res.string.rate_limit_try_again
        is IOException -> Res.string.reviews_error_network
        else -> fallback
    }
