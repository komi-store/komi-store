package zed.rainxch.core.domain.scheduling

// Lets the UI pick a text by code: the message of these exceptions is an internal word.
interface GatewayFailure {
    val failureCode: FailureCode
}
