package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.TaskStage
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.scheduling.UpdateSummary
import kotlin.concurrent.Volatile

internal class UpdateOperationModels {
    class WindowSlot {
        var current: WindowOperation? = null
        var pending: WindowOperation? = null
    }

    data class WaiterTicket(
        val id: Long,
        val demand: TaskDemand,
        val userInitiated: Boolean,
    )

    class WindowOperation(
        val packageName: String,
        val operationId: String,
        val parent: CheckAllOperation?,
        initialSourceKey: String? = null,
    ) {
        val taskKey: String = "update-window:$packageName"
        val parentOperationId: String? = parent?.operationId
        val stage = MutableStateFlow<TaskStage>(TaskStage.Queued(TaskWaitReason.WaitingSlot))
        val outcome = CompletableDeferred<TaskOutcome<UpdateCheckResult>>()
        private val waitersState = MutableStateFlow<List<WaiterTicket>>(emptyList())
        private val nextTicketId = MutableStateFlow(1L)

        var stopRequested: Boolean = false
        var markedZombie: Boolean = false
        var hopIndex: Int = 0

        @Volatile
        var currentHost: String? = null

        @Volatile
        var sourceKey: String? = initialSourceKey
        var zombieHostReported: String? = null
        var zombieEnterReported: CompletableDeferred<Unit>? = null
        var deferRetries: Int = 0
        var waitSignalRetries: Int = 0
        var demandAtRun: TaskDemand = TaskDemand.NormalProgress
        var userInitiatedAtRun: Boolean = false
        var runningAttemptJob: Job? = null
        var stopSupervisorJob: Job? = null
        var deferTimerJob: Job? = null
        var zombieWaitJob: Job? = null

        fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): WaiterTicket {
            val ticket = WaiterTicket(nextTicketId.getAndUpdate { it + 1L }, demand, userInitiated)
            waitersState.update { it + ticket }
            return ticket
        }

        fun removeWaiter(ticket: WaiterTicket) {
            waitersState.update { list -> list.filterNot { it.id == ticket.id } }
        }

        fun hasWaiters(): Boolean = waitersState.value.isNotEmpty()

        fun effectiveDemand(): TaskDemand {
            val ownMax = waitersState.value.maxByOrNull { it.demand.priority }?.demand
            val parentDemand = parent?.takeIf { !it.stopRequested && !it.outcome.isCompleted }?.effectiveDemand()
            return listOfNotNull(ownMax, parentDemand).maxByOrNull { it.priority } ?: TaskDemand.SpareCapacityOnly
        }

        fun isUserInitiated(): Boolean =
            waitersState.value.any { it.userInitiated } ||
                (parent != null && !parent.stopRequested && !parent.outcome.isCompleted && parent.isUserInitiated())

        fun cancelAuxiliaryJobs() {
            stopSupervisorJob?.cancel()
            stopSupervisorJob = null
            deferTimerJob?.cancel()
            deferTimerJob = null
            zombieWaitJob?.cancel()
            zombieWaitJob = null
        }
    }

    class CheckAllOperation(
        val operationId: String,
    ) {
        val stage = MutableStateFlow<TaskStage>(TaskStage.Queued(TaskWaitReason.WaitingSlot))
        val outcome = CompletableDeferred<TaskOutcome<UpdateSummary>>()
        val refreshPackagesSignal = Channel<Unit>(Channel.CONFLATED)
        private val waitersState = MutableStateFlow<List<WaiterTicket>>(emptyList())
        private val nextTicketId = MutableStateFlow(1L)

        var stopRequested: Boolean = false
        var job: Job? = null
        var stopSupervisorJob: Job? = null

        fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): WaiterTicket {
            val ticket = WaiterTicket(nextTicketId.getAndUpdate { it + 1L }, demand, userInitiated)
            waitersState.update { it + ticket }
            return ticket
        }

        fun removeWaiter(ticket: WaiterTicket) {
            waitersState.update { list -> list.filterNot { it.id == ticket.id } }
        }

        fun hasWaiters(): Boolean = waitersState.value.isNotEmpty()

        fun effectiveDemand(): TaskDemand = waitersState.value.maxByOrNull { it.demand.priority }?.demand ?: TaskDemand.SpareCapacityOnly

        fun isUserInitiated(): Boolean = waitersState.value.any { it.userInitiated }
    }

    class WindowHandle(
        private val operation: WindowOperation,
        private val ticket: WaiterTicket,
        private val onWaiterReleased: (WindowOperation) -> Unit,
    ) : TaskHandle<UpdateCheckResult> {
        private val releaseMutex = Mutex()
        private var released = false

        override val stage: StateFlow<TaskStage> get() = operation.stage

        override suspend fun await(): TaskOutcome<UpdateCheckResult> =
            try {
                operation.outcome.await()
            } finally {
                releaseWait()
            }

        override fun detachWait() {
            releaseWait()
        }

        private fun releaseWait() {
            if (released || !releaseMutex.tryLock()) return
            try {
                if (!released) {
                    released = true
                    operation.removeWaiter(ticket)
                    onWaiterReleased(operation)
                }
            } finally {
                releaseMutex.unlock()
            }
        }
    }

    class AllTaskHandle(
        private val operation: CheckAllOperation,
        private val ticket: WaiterTicket,
        private val onWaiterReleased: (CheckAllOperation) -> Unit,
    ) : TaskHandle<UpdateSummary> {
        private val releaseMutex = Mutex()
        private var released = false

        override val stage: StateFlow<TaskStage> get() = operation.stage

        override suspend fun await(): TaskOutcome<UpdateSummary> =
            try {
                operation.outcome.await()
            } finally {
                releaseWait()
            }

        override fun detachWait() {
            releaseWait()
        }

        private fun releaseWait() {
            if (released || !releaseMutex.tryLock()) return
            try {
                if (!released) {
                    released = true
                    operation.removeWaiter(ticket)
                    onWaiterReleased(operation)
                }
            } finally {
                releaseMutex.unlock()
            }
        }
    }
}
