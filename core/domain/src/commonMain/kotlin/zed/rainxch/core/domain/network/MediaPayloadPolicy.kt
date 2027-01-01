package zed.rainxch.core.domain.network

import java.io.IOException

const val ALLOW_OVERSIZE_IMAGE_HEADER = "X-Komi-Allow-Oversize"
const val DEFAULT_MAX_MEDIA_IMAGE_BYTES = 5L * 1024L * 1024L
const val APPROVED_MAX_MEDIA_IMAGE_BYTES = 50L * 1024L * 1024L

class MediaPayloadTooLargeException(
    val bytesObserved: Long,
) : IOException("Media payload exceeded limit: $bytesObserved bytes")
