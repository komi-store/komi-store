package zed.rainxch.details.presentation

import androidx.compose.runtime.Immutable

@Immutable
data class SectionsLoad(
    val phase: SectionsLoadPhase = SectionsLoadPhase.Deferred,
    val readmeFailed: Boolean = false,
    val isRequested: Boolean = false,
) {
    val canStart: Boolean
        get() = phase != SectionsLoadPhase.Loading

    val showsCard: Boolean
        get() =
            when (phase) {
                SectionsLoadPhase.Deferred, SectionsLoadPhase.Failed -> true

                // A load that starts by itself has no card; one that was asked for shows its progress there.
                SectionsLoadPhase.Loading -> isRequested

                SectionsLoadPhase.Loaded -> readmeFailed
            }

    fun begin(isRequested: Boolean = false): SectionsLoad =
        copy(phase = SectionsLoadPhase.Loading, readmeFailed = false, isRequested = isRequested)

    fun finish(
        releasesFailed: Boolean,
        readmeFailed: Boolean,
    ): SectionsLoad =
        SectionsLoad(
            phase = if (releasesFailed) SectionsLoadPhase.Failed else SectionsLoadPhase.Loaded,
            readmeFailed = readmeFailed,
        )
}

enum class SectionsLoadPhase {
    Deferred,
    Loading,
    Loaded,
    Failed,
}
