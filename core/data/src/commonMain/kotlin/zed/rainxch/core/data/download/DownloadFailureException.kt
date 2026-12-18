package zed.rainxch.core.data.download

import zed.rainxch.core.domain.scheduling.FailureCode

class DownloadFailureException(
    val failureCode: FailureCode,
    val targetDirectoryUnavailable: Boolean = false,
    message: String = failureCode.wireName,
    cause: Throwable? = null,
) : Exception(message, cause)
