package zed.rainxch.core.data.download

import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.DownloadSpec

sealed interface AssetRefetchOutcome {
    data class Moved(
        val spec: DownloadSpec,
    ) : AssetRefetchOutcome

    data object Unchanged : AssetRefetchOutcome

    // The release is still listed, but this file is not in it any more.
    data object Removed : AssetRefetchOutcome

    data class Unverifiable(
        val failureCode: FailureCode,
        val detail: String? = null,
    ) : AssetRefetchOutcome
}

interface AssetSourceRefetcher {
    // The spec as the retry should attempt it, or null when nothing moved (the failure stands).
    suspend fun refetch(spec: DownloadSpec): DownloadSpec?

    suspend fun refetchOutcome(spec: DownloadSpec): AssetRefetchOutcome =
        refetch(spec)?.let(AssetRefetchOutcome::Moved) ?: AssetRefetchOutcome.Unchanged
}
