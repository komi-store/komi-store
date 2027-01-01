package zed.rainxch.details.data.repository

import io.ktor.http.HttpStatusCode
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.scheduling.AdapterSignal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class LatestReleaseProbeTest {
    private fun release(
        id: Long,
        tag: String = "v$id.0.0",
        draft: Boolean? = false,
        prerelease: Boolean? = false,
        publishedAt: String? = "2025-01-01T00:00:00Z",
        createdAt: String? = null,
    ) = ReleaseNetwork(
        id = id,
        tagName = tag,
        name = tag,
        draft = draft,
        prerelease = prerelease,
        publishedAt = publishedAt,
        createdAt = createdAt,
        body = "notes $tag",
        tarballUrl = "https://example.com/$tag.tar.gz",
        zipballUrl = "https://example.com/$tag.zip",
        htmlUrl = "https://example.com/releases/$tag",
        assets = emptyList(),
    )

    @Test
    fun okResponseWithPublishedReleaseIsTrusted() {
        val candidate = release(id = 1)
        val probe = classifyLatestReleaseProbe(HttpStatusCode.OK, candidate)
        assertEquals(LatestReleaseProbe.Published(candidate), probe)
        assertEquals(AdapterSignal.Ok, classifyLatestReleaseProbeSignal(probe))
    }

    @Test
    fun notFoundIsClassifiedAsNotPublishedAndReportsSoftGlitch() {
        val probe = classifyLatestReleaseProbe(HttpStatusCode.NotFound, null)
        assertEquals(LatestReleaseProbe.NotPublished, probe)
        assertIs<AdapterSignal.SoftGlitch>(classifyLatestReleaseProbeSignal(probe))
    }

    @Test
    fun draftFromLatestEndpointIsRejectedAsUnsupportedWithSoftGlitch() {
        val probe = classifyLatestReleaseProbe(HttpStatusCode.OK, release(id = 2, draft = true))
        assertEquals(LatestReleaseProbe.Unsupported, probe)
        assertIs<AdapterSignal.SoftGlitch>(classifyLatestReleaseProbeSignal(probe))
    }

    @Test
    fun prereleaseFromLatestEndpointIsRejectedAsUnsupportedWithSoftGlitch() {
        val probe = classifyLatestReleaseProbe(HttpStatusCode.OK, release(id = 3, prerelease = true))
        assertEquals(LatestReleaseProbe.Unsupported, probe)
        assertIs<AdapterSignal.SoftGlitch>(classifyLatestReleaseProbeSignal(probe))
    }

    @Test
    fun okResponseWithUnparseableBodyFallsBackToUnsupported() {
        val probe = classifyLatestReleaseProbe(HttpStatusCode.OK, null)
        assertEquals(LatestReleaseProbe.Unsupported, probe)
        assertIs<AdapterSignal.SoftGlitch>(classifyLatestReleaseProbeSignal(probe))
    }

    @Test
    fun serverErrorFallsBackToUnsupportedAndTransportNullReportsHardFail() {
        assertEquals(
            LatestReleaseProbe.Unsupported,
            classifyLatestReleaseProbe(HttpStatusCode.InternalServerError, null),
        )
        val signal = classifyLatestReleaseProbeSignal(null)
        assertIs<AdapterSignal.HardFail>(signal)
        assertEquals(true, signal.isConnectivityError)
    }

    @Test
    fun listSelectionPicksNewestPublishedIgnoringDraftsAndPrereleases() {
        val older = release(id = 1, publishedAt = "2025-01-01T00:00:00Z")
        val newest = release(id = 2, publishedAt = "2025-06-01T00:00:00Z")
        val newerDraft = release(id = 3, draft = true, publishedAt = "2025-09-01T00:00:00Z")
        val newerPre = release(id = 4, prerelease = true, publishedAt = "2025-08-01T00:00:00Z")

        val chosen = selectLatestPublishedRelease(listOf(older, newerDraft, newerPre, newest))
        assertEquals(newest, chosen)
    }

    @Test
    fun listSelectionFallsBackToCreatedAtAndReturnsNullWhenNonePublished() {
        val legacy = release(id = 1, publishedAt = null, createdAt = "2025-03-01T00:00:00Z")
        val newer = release(id = 2, publishedAt = "2025-04-01T00:00:00Z")
        assertEquals(newer, selectLatestPublishedRelease(listOf(legacy, newer)))
        assertNull(selectLatestPublishedRelease(listOf(release(id = 3, prerelease = true))))
    }
}
