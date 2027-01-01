package zed.rainxch.core.data.download

import zed.rainxch.core.domain.scheduling.FailureCode

// The source answered 404 or 410, or with a file of another size than the release lists: the file we
// were asked for is gone, so the release is worth resolving again. A mirror proves nothing: it says MirrorFailed.
class AssetSourceGoneException(
    val statusCode: Int,
    message: String = "Unexpected code $statusCode",
    val failureCode: FailureCode = FailureCode.AssetExpired,
) : Exception(message)
