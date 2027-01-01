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
        val parent: CheckAllOperation? = null,
    )

    internal interface ManagedOperation<T> {
        val stage: StateFlow<TaskStage>
        val outcome: CompletableDeferred<TaskOutcome<T>>

        fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
            parent: CheckAllOperation? = null,
        ): WaiterTicket

        fun removeWaiter(ticket: WaiterTicket)
    }

    private class WaiterGroup {
        private val waitersState = MutableStateFlow<List<WaiterTicket>>(emptyList())
        private val nextTicketId = MutableStateFlow(1L)

        fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
            parent: CheckAllOperation? = null,
        ): WaiterTicket {
            val ticket = WaiterTicket(nextTicketId.getAndUpdate { it + 1L }, demand, userInitiated, parent)
            waitersState.update { it + ticket }
            return ticket
        }

        fun removeWaiter(ticket: WaiterTicket) {
            waitersState.update { list -> list.filterNot { it.id == ticket.id } }
        }

        fun hasWaiters(): Boolean = waitersState.value.isNotEmpty()

        fun maxDemand(): TaskDemand? = waitersState.value.maxByOrNull { it.demand.priority }?.demand

        fun anyUserInitiated(): Boolean = waitersState.value.any { it.userInitiated }

        fun maxStandaloneDemand(): TaskDemand? =
            waitersState.value
                .filter { it.parent == null }
                .maxByOrNull { it.demand.priority }
                ?.demand

        fun anyStandaloneUserInitiated(): Boolean = waitersState.value.any { it.parent == null && it.userInitiated }

        fun activeParents(): List<CheckAllOperation> =
            waitersState.value
                .asSequence()
                .mapNotNull { it.parent }
                .filter { it.isActive() }
                .toList()
    }

    @Suppress("TooManyFunctions")
    class WindowOperation(
        val packageName: String,
        val operationId: String,
        val parent: CheckAllOperation? = null,
        val isUserRetry: Boolean = false,
    ) : ManagedOperation<UpdateCheckResult> {
        val taskKey: String = "update-window:$packageName"
        val parentOperationId: String? get() = activeParents().lastOrNull()?.operationId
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
        private var demandSnapshot: TaskDemand = TaskDemand.SpareCapacityOnly
        private var userInitiatedSnapshot: Boolean = false

        override fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
            parent: CheckAllOperation?,
        ): WaiterTicket {
            recordRequest(demand, userInitiated)
            parent?.takeIf { it.isActive() }?.let { activeParent ->
                recordRequest(activeParent.effectiveDemand(), activeParent.isUserInitiated())
            }
            return waiters.addWaiter(demand, userInitiated, parent)
        }

        override fun removeWaiter(ticket: WaiterTicket) {
            waiters.removeWaiter(ticket)
        }

        fun hasWaiters(): Boolean = waiters.hasWaiters()

        fun effectiveDemand(): TaskDemand {
            val current =
                (
                    listOfNotNull(waiters.maxStandaloneDemand()) +
                        activeParents().map { it.effectiveDemand() }
                ).maxByOrNull { it.priority } ?: TaskDemand.SpareCapacityOnly
            recordRequest(current, userInitiatedSnapshot)
            return current
        }

        fun isUserInitiated(): Boolean {
            val current =
                waiters.anyStandaloneUserInitiated() ||
                    activeParents().any { it.isUserInitiated() }
            if (current) userInitiatedSnapshot = true
            return current
        }

        fun snapshotDemand(): TaskDemand = demandSnapshot

        fun snapshotUserInitiated(): Boolean = userInitiatedSnapshot

        fun captureLiveRequestSnapshot() {
            effectiveDemand()
            isUserInitiated()
        }

        private fun activeParents(): List<CheckAllOperation> {
            val waiterParents = waiters.activeParents()
            if (waiterParents.isNotEmpty()) return waiterParents
            return listOfNotNull(parent?.takeIf { it.isActive() })
        }

        private fun recordRequest(
            demand: TaskDemand,
            userInitiated: Boolean,
        ) {
            if (demand.priority > demandSnapshot.priority) demandSnapshot = demand
            if (userInitiated) userInitiatedSnapshot = true
        }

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

        // Guarded by UpdateTasksImpl.registryMutex: joins are rejected after the runner closes
        // its refresh gate so the caller waits for this run and starts a fresh round.
        var acceptingRefresh: Boolean = true
        private var demandSnapshot: TaskDemand = TaskDemand.SpareCapacityOnly
        private var userInitiatedSnapshot: Boolean = false

        override fun addWaiter(
            demand: TaskDemand,
            userInitiated: Boolean,
            parent: CheckAllOperation?,
        ): WaiterTicket {
            recordRequest(demand, userInitiated)
            return waiters.addWaiter(demand, userInitiated)
        }

        override fun removeWaiter(ticket: WaiterTicket) {
            waiters.removeWaiter(ticket)
        }

        fun hasWaiters(): Boolean = waiters.hasWaiters()

        fun effectiveDemand(): TaskDemand {
            val current = waiters.maxDemand() ?: TaskDemand.SpareCapacityOnly
            recordRequest(current, false)
            return current
        }

        fun isUserInitiated(): Boolean {
            val current = waiters.anyUserInitiated()
            if (current) userInitiatedSnapshot = true
            return current
        }

        fun snapshotDemand(): TaskDemand = demandSnapshot

        fun snapshotUserInitiated(): Boolean = userInitiatedSnapshot

        fun isActive(): Boolean = !stopRequested && !outcome.isCompleted

        fun updateStageIfActive(stage: TaskStage) {
            if (stopRequested || outcome.isCompleted) return
            this.stage.value = stage
        }

        private fun recordRequest(
            demand: TaskDemand,
            userInitiated: Boolean,
        ) {
            if (demand.priority > demandSnapshot.priority) demandSnapshot = demand
            if (userInitiated) userInitiatedSnapshot = true
        }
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
