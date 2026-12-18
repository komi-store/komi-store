package zed.rainxch.core.domain.scheduling

class GatewayAccessDeniedException(
    val notice: GatewayAccessNotice,
    val failureCode: FailureCode,
    val reason: String = failureCode.wireName,
) : Exception(reason)
