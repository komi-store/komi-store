package zed.rainxch.auth.data.network

import zed.rainxch.core.data.scheduling.AdapterSignal

class BackendHttpException(
    val statusCode: Int,
    message: String,
    val signal: AdapterSignal? = null,
) : Exception(message)
