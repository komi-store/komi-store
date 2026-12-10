package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CancellationException
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket

@Suppress("TooManyFunctions")
class DefaultSceneRegistry : SceneRegistry {
    private val lock = Any()
    private val activeBySlot = mutableMapOf<SceneSlot, SceneTicket>()
    private val stages = mutableMapOf<SceneTicket, SceneLifecycleStage>()
    private val cancellations = mutableMapOf<SceneTicket, LinkedHashMap<Long, () -> Unit>>()
    private val dirtySlots = mutableSetOf<SceneSlot>()
    private var nextRegistrationId = 1L

    override fun enterVisible(ticket: SceneTicket) {
        val toCancel =
            synchronized(lock) {
                val previous = activeBySlot[ticket.slot]
                val displaced =
                    if (previous != null && previous != ticket) {
                        stages.remove(previous)
                        cancellations
                            .remove(previous)
                            ?.values
                            ?.toList()
                            .orEmpty()
                    } else {
                        emptyList()
                    }
                activeBySlot[ticket.slot] = ticket
                stages[ticket] = SceneLifecycleStage.Visible
                displaced
            }
        invokeCallbacksSafely(toCancel)
    }

    override fun markInvisibleBackable(ticket: SceneTicket) {
        val toCancel =
            synchronized(lock) {
                val current = stages[ticket]
                if (current == null || current == SceneLifecycleStage.Closed || current == SceneLifecycleStage.Parked) {
                    emptyList()
                } else {
                    stages[ticket] = SceneLifecycleStage.InvisibleBackable
                    cancellations
                        .remove(ticket)
                        ?.values
                        ?.toList()
                        .orEmpty()
                }
            }
        invokeCallbacksSafely(toCancel)
    }

    override fun park(ticket: SceneTicket) {
        val toCancel =
            synchronized(lock) {
                if (activeBySlot[ticket.slot] == ticket) {
                    activeBySlot.remove(ticket.slot)
                }
                if (stages[ticket] != null) {
                    stages[ticket] = SceneLifecycleStage.Parked
                }
                cancellations
                    .remove(ticket)
                    ?.values
                    ?.toList()
                    .orEmpty()
            }
        invokeCallbacksSafely(toCancel)
    }

    override fun close(ticket: SceneTicket) {
        val toCancel =
            synchronized(lock) {
                if (activeBySlot[ticket.slot] == ticket) {
                    activeBySlot.remove(ticket.slot)
                }
                stages.remove(ticket)
                cancellations
                    .remove(ticket)
                    ?.values
                    ?.toList()
                    .orEmpty()
            }
        invokeCallbacksSafely(toCancel)
    }

    override fun registerCancellation(
        ticket: SceneTicket,
        onCancel: () -> Unit,
    ): SceneCancelRegistration {
        var cancelImmediately = false
        var regId = 0L
        synchronized(lock) {
            val currentStage = stages[ticket]
            if (currentStage == SceneLifecycleStage.Visible) {
                regId = nextRegistrationId++
                cancellations.getOrPut(ticket) { LinkedHashMap() }[regId] = onCancel
            } else {
                cancelImmediately = true
            }
        }
        if (cancelImmediately) {
            invokeCallbacksSafely(listOf(onCancel))
            return NO_OP_REGISTRATION
        }
        return SceneCancelRegistration {
            synchronized(lock) {
                val bucket = cancellations[ticket] ?: return@synchronized
                bucket.remove(regId)
                if (bucket.isEmpty()) {
                    cancellations.remove(ticket)
                }
            }
        }
    }

    override fun stageOf(ticket: SceneTicket): SceneLifecycleStage =
        synchronized(lock) {
            stages[ticket] ?: SceneLifecycleStage.Closed
        }

    override fun activeTicket(slot: SceneSlot): SceneTicket? =
        synchronized(lock) {
            activeBySlot[slot]
        }

    override fun markDirty(slot: SceneSlot) {
        synchronized(lock) {
            dirtySlots += slot
        }
    }

    override fun consumeDirty(slot: SceneSlot): Boolean =
        synchronized(lock) {
            dirtySlots.remove(slot)
        }

    override fun isDirty(slot: SceneSlot): Boolean =
        synchronized(lock) {
            slot in dirtySlots
        }

    @Suppress("TooGenericExceptionCaught")
    private fun invokeCallbacksSafely(callbacks: List<() -> Unit>) {
        for (callback in callbacks) {
            try {
                callback()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
        }
    }

    private companion object {
        val NO_OP_REGISTRATION = SceneCancelRegistration {}
    }
}
