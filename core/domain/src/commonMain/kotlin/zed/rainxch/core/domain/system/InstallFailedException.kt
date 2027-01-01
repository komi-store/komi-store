package zed.rainxch.core.domain.system

class InstallFailedException(
    val reason: InstallFailureReason,
    message: String,
) : IllegalStateException(message)

val Throwable.installFailureReason: InstallFailureReason
    get() = (this as? InstallFailedException)?.reason ?: InstallFailureReason.UNKNOWN
