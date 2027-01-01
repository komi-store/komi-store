package zed.rainxch.core.presentation.utils

import org.jetbrains.compose.resources.StringResource
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.install_failed_blocked
import zed.rainxch.githubstore.core.presentation.res.install_failed_conflict
import zed.rainxch.githubstore.core.presentation.res.install_failed_incompatible
import zed.rainxch.githubstore.core.presentation.res.install_failed_invalid
import zed.rainxch.githubstore.core.presentation.res.install_failed_permission
import zed.rainxch.githubstore.core.presentation.res.install_failed_storage
import zed.rainxch.githubstore.core.presentation.res.install_failed_unknown

val InstallFailureReason.messageResource: StringResource
    get() =
        when (this) {
            InstallFailureReason.CONFLICT -> Res.string.install_failed_conflict
            InstallFailureReason.STORAGE -> Res.string.install_failed_storage
            InstallFailureReason.INCOMPATIBLE -> Res.string.install_failed_incompatible
            InstallFailureReason.BLOCKED -> Res.string.install_failed_blocked
            InstallFailureReason.INVALID -> Res.string.install_failed_invalid
            InstallFailureReason.PERMISSION -> Res.string.install_failed_permission
            InstallFailureReason.UNKNOWN -> Res.string.install_failed_unknown
        }
