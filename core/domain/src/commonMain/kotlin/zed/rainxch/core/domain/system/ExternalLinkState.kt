package zed.rainxch.core.domain.system

enum class ExternalLinkState {
    PENDING_REVIEW,
    MATCHED,
    SKIPPED,
    NEVER_ASK,

    // Taken out of the Library by the user: only a scan they start themselves offers it again.
    REMOVED,
}
