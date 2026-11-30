package zed.rainxch.apps.presentation.model

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import zed.rainxch.core.domain.model.update.EvidenceField

data class AppItem(
    val installedApp: InstalledAppUi,
    val updateState: UpdateState = UpdateState.Idle,
    val downloadProgress: Int? = null,
    val error: String? = null,
    val isBusy: Boolean = false,
    val hasFilter: Boolean = false,
    val hasPin: Boolean = false,
    val canSkipVersion: Boolean = false,
    val versionLabel: String = "",
    val idleVersionLabel: String = "",
    val versionTargetVersion: String? = null,
    val isVersionDowngrade: Boolean = false,
    val ratingAverage: Double? = null,
    val ratingCount: Int = 0,
    val updateCheckIncomplete: Boolean = false,
    val missingEvidence: ImmutableList<EvidenceField> = persistentListOf(),
)

val AppItem.showsUpdateCheckIncomplete: Boolean
    get() =
        updateCheckIncomplete &&
            !installedApp.isUpdateAvailable &&
            installedApp.updateCheckEnabled &&
            !installedApp.isPendingInstall
