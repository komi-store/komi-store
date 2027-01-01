package zed.rainxch.auth.data.network

import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthControlSignalClassifier

// Typed OAuth device-flow protocol failure. The concrete error code is preserved for business
// mapping (pending / slow_down / access_denied / expired_token) instead of being flattened into
// an opaque IllegalStateException string.
class OAuthProtocolException(
    val errorCode: String,
    val errorDescription: String? = null,
) : Exception(
        buildString {
            append(errorCode)
            if (!errorDescription.isNullOrBlank()) {
                append(": ")
                append(errorDescription)
            }
        },
    ) {
    val normalizedCode: String
        get() = errorCode.trim().lowercase()

    val signal: AdapterSignal?
        get() = AuthControlSignalClassifier.classifyProtocolError(errorCode)
}
