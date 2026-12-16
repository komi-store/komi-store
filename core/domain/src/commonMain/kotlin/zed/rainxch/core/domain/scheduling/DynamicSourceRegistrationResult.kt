package zed.rainxch.core.domain.scheduling

sealed interface DynamicSourceRegistrationResult {
    data class Registered(
        val sourceKey: String,
    ) : DynamicSourceRegistrationResult

    data class Rejected(
        val reason: String,
    ) : DynamicSourceRegistrationResult
}
