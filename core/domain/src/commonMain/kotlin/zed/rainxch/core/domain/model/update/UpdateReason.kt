package zed.rainxch.core.domain.model.update

enum class UpdateReason {
    VERSION_ADVANCED,
    SAME_VERSION_REPUBLISHED,
    PUBLISH_TIMESTAMP_ADVANCED,
    INSTALLED_FILE_MATCH,
    SKIPPED,
    UP_TO_DATE,
    INSUFFICIENT_EVIDENCE,
}
