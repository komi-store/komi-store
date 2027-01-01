package zed.rainxch.details.data.repository

import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.scheduling.AdapterSignal

internal sealed interface LatestReleaseProbe {
    data class Published(
        val release: ReleaseNetwork,
    ) : LatestReleaseProbe

    data object NotPublished : LatestReleaseProbe

    data object Unsupported : LatestReleaseProbe
}

// Pure classification for /releases/latest responses. Only a 2xx decodable non-draft,
// non-prerelease release is trusted; 404 is NotPublished and anything else falls back to the list.
internal fun classifyLatestReleaseProbe(
    status: HttpStatusCode,
    release: ReleaseNetwork?,
): LatestReleaseProbe =
    when {
        status == HttpStatusCode.NotFound -> {
            LatestReleaseProbe.NotPublished
        }

        !status.isSuccess() || release == null -> {
            LatestReleaseProbe.Unsupported
        }

        release.draft == true || release.prerelease == true -> {
            LatestReleaseProbe.Unsupported
        }

        else -> {
            LatestReleaseProbe.Published(release)
        }
    }

// Preserved list-selection rule: newest non-draft, non-prerelease ordered by publishedAt with
// createdAt fallback for legacy releases missing publishedAt.
internal fun selectLatestPublishedRelease(releases: List<ReleaseNetwork>): ReleaseNetwork? =
    releases
        .asSequence()
        .filter { it.draft != true && it.prerelease != true }
        .maxByOrNull { it.publishedAt ?: it.createdAt ?: "" }

// Maps short-endpoint probe outcomes to gateway signals. 404 and unsupported payloads must report
// SoftGlitch rather than TargetTerminal(TargetNotFound) so pre-release-only repos never poison the channel.
internal fun classifyLatestReleaseProbeSignal(probe: LatestReleaseProbe?): AdapterSignal =
    when (probe) {
        is LatestReleaseProbe.Published -> AdapterSignal.Ok
        LatestReleaseProbe.NotPublished -> AdapterSignal.SoftGlitch("latest_release_not_published")
        LatestReleaseProbe.Unsupported -> AdapterSignal.SoftGlitch("latest_release_unsupported")
        null -> AdapterSignal.HardFail("latest_release_transport_error", isConnectivityError = true)
    }
