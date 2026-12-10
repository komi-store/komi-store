package zed.rainxch.core.domain.scheduling

sealed interface DynamicStepDirective {
    data class RequestNextHop(
        val host: String,
        val url: String,
        val credentialGroup: String = "js:anon",
    ) : DynamicStepDirective

    data class SuspendForUserChallenge(
        val challengeId: String,
        val display: SourceDisplayPayload? = null,
    ) : DynamicStepDirective

    data class Complete(
        val display: SourceDisplayPayload,
    ) : DynamicStepDirective

    data class Fail(
        val penalizeChannel: Boolean,
        val detail: String? = null,
        val display: SourceDisplayPayload? = null,
    ) : DynamicStepDirective
}
