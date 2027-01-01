package zed.rainxch.core.domain.scheduling

enum class TaskWaitReason(
    val wireName: String,
) {
    WaitingSlot("waitingSlot"),
    WaitingCooldown("waitingCooldown"),
    RetryingHop("retryingHop"),
    WaitingDb("waitingDb"),
}
