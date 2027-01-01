package zed.rainxch.details.presentation.utils

import org.jetbrains.compose.resources.StringResource
import zed.rainxch.core.domain.model.error.StarUpdateException
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.star_not_allowed
import zed.rainxch.githubstore.core.presentation.res.star_sign_in_required
import zed.rainxch.githubstore.core.presentation.res.star_update_failed

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404

// The user is looking at the repository, so a 404 means that the sign-in may not see or star it.
internal fun Throwable.starErrorResource(): StringResource =
    when ((this as? StarUpdateException)?.statusCode) {
        HTTP_UNAUTHORIZED -> Res.string.star_sign_in_required
        HTTP_FORBIDDEN, HTTP_NOT_FOUND -> Res.string.star_not_allowed
        else -> Res.string.star_update_failed
    }
