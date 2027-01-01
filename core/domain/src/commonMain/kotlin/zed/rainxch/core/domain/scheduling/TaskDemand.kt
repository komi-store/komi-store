package zed.rainxch.core.domain.scheduling

// Higher priority wins when the single-entry pump selects the next queued candidate.
enum class TaskDemand(
    val priority: Int,
) {
    SpareCapacityOnly(0),
    NormalProgress(1),
    ForegroundNeeded(2),
}
