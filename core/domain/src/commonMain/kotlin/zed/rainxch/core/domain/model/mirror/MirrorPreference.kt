package zed.rainxch.core.domain.model.mirror

sealed interface MirrorPreference {
    data object DirectOnly : MirrorPreference

    data class AutoPool(
        val enabledIds: Set<String>,
    ) : MirrorPreference

    data class PinnedSingle(
        val id: String,
        val onlyThisMirror: Boolean = false,
    ) : MirrorPreference
}
