package zed.rainxch.tweaks.presentation.mirror

import zed.rainxch.core.domain.model.mirror.MirrorRemoved

sealed interface MirrorPickerEvent {
    data class MirrorRemovedNotice(
        val notice: MirrorRemoved,
    ) : MirrorPickerEvent

    data object MinimumReleaseRouteRequired : MirrorPickerEvent

    data class OpenUrl(
        val url: String,
    ) : MirrorPickerEvent
}
