package zed.rainxch.details.presentation

import androidx.compose.runtime.Immutable

@Immutable
data class SectionsLoad(
    val phase: SectionsLoadPhase = SectionsLoadPhase.Deferred,
    val readmeFailed: Boolean = false,
) {
    val canStart: Boolean
        get() = phase != SectionsLoadPhase.Loading

    val showsCard: Boolean
        get() = phase != SectionsLoadPhase.Loaded || readmeFailed

    fun begin(): SectionsLoad = copy(phase = SectionsLoadPhase.Loading, readmeFailed = false)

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
