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

    internal interface ManagedOperation<T> {
        val stage: StateFlow<TaskStage>
        val outcome: CompletableDeferred<TaskOutcome<T>>

        fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): WaiterTicket

        fun removeWaiter(ticket: WaiterTicket)
    }

    private class WaiterGroup {
        private val waitersState = MutableStateFlow<List<WaiterTicket>>(emptyList())
        private val nextTicketId = MutableStateFlow(1L)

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

        fun maxDemand(): TaskDemand? = waitersState.value.maxByOrNull { it.demand.priority }?.demand

        fun anyUserInitiated(): Boolean = waitersState.value.any { it.userInitiated }
    }

    class WindowOperation(
        val packageName: String,
        val operationId: String,
        val parent: CheckAllOperation?,
    ) : ManagedOperation<UpdateCheckResult> {
        val taskKey: String = "update-window:$packageName"
        val parentOperationId: String? = parent?.operationId
        override val stage = MutableStateFlow<TaskStage>(TaskStage.Queued(TaskWaitReason.WaitingSlot))
        override val outcome = CompletableDeferred<TaskOutcome<UpdateCheckResult>>()
        private val waiters = WaiterGroup()

        @Volatile
        var stopRequested: Boolean = false
        var ranAtLeastOnce: Boolean = false
        var demandAtRun: TaskDemand = TaskDemand.NormalProgress
        var userInitiatedAtRun: Boolean = false
        var runningAttemptJob: Job? = null
        var stopSupervisorJob: Job? = null
        var promotionJob: Job? = null

        override fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): WaiterTicket = waiters.addWaiter(demand, userInitiated)

        override fun removeWaiter(ticket: WaiterTicket) {
            waiters.removeWaiter(ticket)
        }

        fun hasWaiters(): Boolean = waiters.hasWaiters()

        fun effectiveDemand(): TaskDemand {
            val ownMax = waiters.maxDemand()
            val parentDemand = parent?.takeIf { !it.stopRequested && !it.outcome.isCompleted }?.effectiveDemand()
            return listOfNotNull(ownMax, parentDemand).maxByOrNull { it.priority } ?: TaskDemand.SpareCapacityOnly
        }

        fun isUserInitiated(): Boolean =
            waiters.anyUserInitiated() ||
                (parent != null && !parent.stopRequested && !parent.outcome.isCompleted && parent.isUserInitiated())

        fun cancelAuxiliaryJobs() {
            stopSupervisorJob?.cancel()
            stopSupervisorJob = null
            promotionJob?.cancel()
            promotionJob = null
        }
    }

    class CheckAllOperation(
        val operationId: String,
    ) : ManagedOperation<UpdateSummary> {
        override val stage = MutableStateFlow<TaskStage>(TaskStage.Queued(TaskWaitReason.WaitingSlot))
        override val outcome = CompletableDeferred<TaskOutcome<UpdateSummary>>()
        val refreshPackagesSignal = Channel<Unit>(Channel.CONFLATED)
        private val waiters = WaiterGroup()

        @Volatile
        var stopRequested: Boolean = false
        var job: Job? = null
        var stopSupervisorJob: Job? = null

        override fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): WaiterTicket = waiters.addWaiter(demand, userInitiated)

        override fun removeWaiter(ticket: WaiterTicket) {
            waiters.removeWaiter(ticket)
        }

        fun hasWaiters(): Boolean = waiters.hasWaiters()

        fun effectiveDemand(): TaskDemand = waiters.maxDemand() ?: TaskDemand.SpareCapacityOnly

        fun isUserInitiated(): Boolean = waiters.anyUserInitiated()
    }

    internal open class ManagedTaskHandle<T, O : ManagedOperation<T>>(
        private val operation: O,
        private val ticket: WaiterTicket,
        private val onWaiterReleased: (O) -> Unit,
    ) : TaskHandle<T> {
        private val releaseMutex = Mutex()
        private var released = false

        override val stage: StateFlow<TaskStage> get() = operation.stage

        override suspend fun await(): TaskOutcome<T> =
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

    class WindowHandle(
        operation: WindowOperation,
        ticket: WaiterTicket,
        onWaiterReleased: (WindowOperation) -> Unit,
    ) : ManagedTaskHandle<UpdateCheckResult, WindowOperation>(operation, ticket, onWaiterReleased)

    class AllTaskHandle(
        operation: CheckAllOperation,
        ticket: WaiterTicket,
        onWaiterReleased: (CheckAllOperation) -> Unit,
    ) : ManagedTaskHandle<UpdateSummary, CheckAllOperation>(operation, ticket, onWaiterReleased)
}
