package zed.rainxch.core.domain.scheduling

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class SceneSlot {
    ExploreTab,
    ChartsTab,
    SearchTab,
    AppsTab,
    DetailPane,
    DeveloperProfile,
    ModalSheet,
    StackScreen,
}

const val SCENE_TICKET_HEADER = "X-Komi-Scene-Ticket"
const val BACKGROUND_RESIDENT_HEADER_VALUE = "BACKGROUND_RESIDENT"

data class SceneTicket(
    val slot: SceneSlot,
    val contentKey: String,
) {
    fun toHeaderValue(): String = "${slot.name}|$contentKey"
}

sealed interface RequestResidency {
    data class SceneBound(
        val ticket: SceneTicket,
    ) : RequestResidency

    data object BackgroundResident : RequestResidency

    data object Unspecified : RequestResidency
}

class RequestResidencyElement(
    val residency: RequestResidency,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestResidencyElement>
}

enum class SceneLifecycleStage {
    Visible,
    InvisibleBackable,
    Parked,
    Closed,
}

fun interface SceneCancelRegistration {
    fun unregister()
}

@Suppress("TooManyFunctions")
interface SceneRegistry {
    fun enterVisible(ticket: SceneTicket)

    fun markInvisibleBackable(ticket: SceneTicket)

    fun park(ticket: SceneTicket)

    fun close(ticket: SceneTicket)

    fun registerCancellation(
        ticket: SceneTicket,
        onCancel: () -> Unit,
    ): SceneCancelRegistration

    fun stageOf(ticket: SceneTicket): SceneLifecycleStage

    fun activeTicket(slot: SceneSlot): SceneTicket?

    fun isVisible(ticket: SceneTicket): Boolean = stageOf(ticket) == SceneLifecycleStage.Visible

    fun isVisible(slot: SceneSlot): Boolean = activeTicket(slot)?.let { stageOf(it) == SceneLifecycleStage.Visible } == true

    fun invisibleSinceMonotonicMs(ticket: SceneTicket): Long? = null

    fun isDeactivated(ticket: SceneTicket): Boolean = !isVisible(ticket) && invisibleSinceMonotonicMs(ticket) != null

    fun markDirty(slot: SceneSlot)

    fun consumeDirty(slot: SceneSlot): Boolean

    fun isDirty(slot: SceneSlot): Boolean
}
