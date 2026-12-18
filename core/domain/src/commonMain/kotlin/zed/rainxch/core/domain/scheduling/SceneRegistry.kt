package zed.rainxch.core.domain.scheduling

enum class SceneSlot {
    ExploreTab,
    ChartsTab,
    SearchTab,
    AppsTab,
    DetailPane,
    DeveloperProfile,
    ModalSheet,
}

data class SceneTicket(
    val slot: SceneSlot,
    val contentKey: String,
)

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

    fun markDirty(slot: SceneSlot)

    fun consumeDirty(slot: SceneSlot): Boolean

    fun isDirty(slot: SceneSlot): Boolean
}
