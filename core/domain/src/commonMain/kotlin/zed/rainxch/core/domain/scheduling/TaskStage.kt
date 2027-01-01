package zed.rainxch.core.domain.scheduling

sealed interface TaskStage {
    val wireName: String

    data class Queued(
        val waitReason: TaskWaitReason = TaskWaitReason.WaitingSlot,
    ) : TaskStage {
        override val wireName: String = "queued"
    }

    data class Running(
        val completedCount: Int = 0,
        val totalCount: Int = 0,
    ) : TaskStage {
        override val wireName: String = "running"
    }

    data object Stopping : TaskStage {
        override val wireName: String = "stopping"
    }

    data object Terminal : TaskStage {
        override val wireName: String = "terminal"
    }
}
