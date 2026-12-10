package zed.rainxch.core.domain.scheduling

sealed interface DynamicSessionOutcome {
    data class Completed(
        val display: SourceDisplayPayload,
    ) : DynamicSessionOutcome

    data class Failed(
        val code: FailureCode,
        val detail: String? = null,
        val display: SourceDisplayPayload? = null,
    ) : DynamicSessionOutcome

    data object Cancelled : DynamicSessionOutcome
}
