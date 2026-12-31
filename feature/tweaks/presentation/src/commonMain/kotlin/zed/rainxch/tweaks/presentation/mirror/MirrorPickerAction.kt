package zed.rainxch.tweaks.presentation.mirror

import zed.rainxch.core.domain.model.mirror.MirrorRemoved

sealed interface MirrorPickerAction {
    data object OnNavigateBack : MirrorPickerAction

    data class OnSelectMode(
        val mode: MirrorRoutingMode,
    ) : MirrorPickerAction

    data class OnTogglePoolMirror(
        val mirrorId: String,
    ) : MirrorPickerAction

    data class OnPinMirror(
        val mirrorId: String,
    ) : MirrorPickerAction

    data class OnSetPinnedOnlyThisMirror(
        val onlyThisMirror: Boolean,
    ) : MirrorPickerAction

    data object OnCustomMirrorClicked : MirrorPickerAction

    data class OnCustomDraftChanged(
        val value: String,
    ) : MirrorPickerAction

    data object OnCustomMirrorConfirm : MirrorPickerAction

    data object OnCustomMirrorClear : MirrorPickerAction

    data object OnCustomMirrorDismiss : MirrorPickerAction

    data object OnMeasureLatencies : MirrorPickerAction

    data object OnPickFastest : MirrorPickerAction

    data object OnTestConnection : MirrorPickerAction

    data object OnRefreshCatalog : MirrorPickerAction

    data object OnDeployYourOwnClicked : MirrorPickerAction

    data class OnRemovedNoticeShown(
        val notice: MirrorRemoved,
    ) : MirrorPickerAction
}
