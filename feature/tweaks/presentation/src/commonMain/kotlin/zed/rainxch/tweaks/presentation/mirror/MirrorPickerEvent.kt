package zed.rainxch.tweaks.presentation.mirror

import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorRemoved

sealed interface MirrorPickerEvent {
    data class MirrorRemovedNotice(
        val notice: MirrorRemoved,
    ) : MirrorPickerEvent

    data class FastestMirrorChosen(
        val mirror: MirrorConfig,
        val latencyMs: Int,
    ) : MirrorPickerEvent

    data object NoMirrorResponded : MirrorPickerEvent

    data object MinimumReleaseRouteRequired : MirrorPickerEvent

    data class OpenUrl(
        val url: String,
    ) : MirrorPickerEvent
}
