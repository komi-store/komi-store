package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExternalMatchMergingTest {
    @Test
    fun fingerprintOnlySuggestionIsCappedBelowAutoLink() {
        val merged =
            mergeMatchSuggestions(
                listOf(
                    suggestion(
                        owner = "bikram-agarwal",
                        repo = "FilePipe",
                        confidence = 0.92,
                        source = RepoMatchSource.FINGERPRINT,
                    ),
                ),
            )

        assertEquals(1, merged.size)
        assertEquals(FINGERPRINT_ONLY_CONFIDENCE, merged.single().confidence)
        assertTrue(merged.single().confidence < 0.85)
    }

    @Test
    fun fingerprintFromTwoSourcesIsStillCapped() {
        val merged =
            mergeMatchSuggestions(
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "FilePipe", 0.9, RepoMatchSource.FINGERPRINT),
                ),
            )

        assertEquals(1, merged.size)
        assertEquals(FINGERPRINT_ONLY_CONFIDENCE, merged.single().confidence)
    }

    @Test
    fun corroboratedSuggestionKeepsItsConfidence() {
        val merged =
            mergeMatchSuggestions(
                listOf(
                    suggestion("bikram-agarwal", "ObtainX", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "ObtainX", 0.95, RepoMatchSource.MANIFEST),
                ),
            )

        assertEquals(1, merged.size)
        assertEquals(0.95, merged.single().confidence)
        assertEquals(RepoMatchSource.MANIFEST, merged.single().source)
    }

    @Test
    fun corroboratedRepoOutranksFingerprintOnlyRepo() {
        val merged =
            mergeMatchSuggestions(
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "ObtainX", 0.9, RepoMatchSource.SEARCH),
                ),
            )

        assertEquals(listOf("ObtainX", "FilePipe"), merged.map { it.repo })
    }

    private fun suggestion(
        owner: String,
        repo: String,
        confidence: Double,
        source: RepoMatchSource,
    ): RepoMatchSuggestion =
        RepoMatchSuggestion(
            owner = owner,
            repo = repo,
            confidence = confidence,
            source = source,
        )
}
