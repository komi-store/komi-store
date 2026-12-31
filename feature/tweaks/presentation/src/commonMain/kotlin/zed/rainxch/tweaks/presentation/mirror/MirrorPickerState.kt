package zed.rainxch.tweaks.presentation.mirror

import org.jetbrains.compose.resources.StringResource
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference

enum class MirrorRoutingMode {
    DIRECT_ONLY,
    AUTO_POOL,
    PINNED_SINGLE,
}

data class MirrorPickerState(
    val mirrors: List<MirrorConfig> = emptyList(),
    val measuredLatencies: Map<String, Int> = emptyMap(),
    val isMeasuringLatencies: Boolean = false,
    val isPickingFastest: Boolean = false,
    val preference: MirrorPreference = MirrorPreference.DirectOnly,
    val customTemplate: String = "",
    val isCustomDialogVisible: Boolean = false,
    val customDraft: String = "",
    val customDraftError: StringResource? = null,
    val isTesting: Boolean = false,
    val testResult: TestResult? = null,
    val isRefreshing: Boolean = false,
    // Pinned was tapped but no mirror is picked yet, so the saved preference still applies.
    val isChoosingPinnedMirror: Boolean = false,
) {
    val routingMode: MirrorRoutingMode
        get() =
            when {
                isChoosingPinnedMirror -> MirrorRoutingMode.PINNED_SINGLE
                preference is MirrorPreference.AutoPool -> MirrorRoutingMode.AUTO_POOL
                preference is MirrorPreference.PinnedSingle -> MirrorRoutingMode.PINNED_SINGLE
                else -> MirrorRoutingMode.DIRECT_ONLY
            }
}
