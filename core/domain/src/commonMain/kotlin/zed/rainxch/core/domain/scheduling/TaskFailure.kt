package zed.rainxch.core.domain.scheduling

data class TaskFailure(
    val code: FailureCode,
    val retryAfterMs: Long? = null,
    val detail: String? = null,
) {
    val reasonCode: String get() = code.wireName
}
