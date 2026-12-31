package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExternalMatchMergingTest {
    @Test
    fun fingerprint_only_suggestion_is_capped_below_auto_link() {
        val merged =
            mergeMatchSuggestions(
                candidate(),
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
    fun fingerprint_from_two_sources_is_still_capped() {
        val merged =
            mergeMatchSuggestions(
                candidate(),
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "FilePipe", 0.9, RepoMatchSource.FINGERPRINT),
                ),
            )

        assertEquals(1, merged.size)
        assertEquals(FINGERPRINT_ONLY_CONFIDENCE, merged.single().confidence)
    }

    @Test
    fun corroborated_suggestion_keeps_its_confidence() {
        val merged =
            mergeMatchSuggestions(
                candidate(),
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
    fun repo_named_like_the_app_comes_first_among_repos_with_the_same_key() {
        val merged =
            mergeMatchSuggestions(
                candidate(appLabel = "ObtainX", packageName = "dev.bikram.obtainx"),
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", FINGERPRINT_ONLY_CONFIDENCE, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "ObtainX", 0.92, RepoMatchSource.FINGERPRINT),
                ),
            )

        assertEquals(listOf("ObtainX", "FilePipe"), merged.map { it.repo })
    }

    @Test
    fun fingerprint_only_repo_named_like_the_app_is_still_capped() {
        val merged =
            mergeMatchSuggestions(
                candidate(appLabel = "ObtainX", packageName = "dev.bikram.obtainx"),
                listOf(suggestion("bikram-agarwal", "ObtainX", 0.92, RepoMatchSource.FINGERPRINT)),
            )

        assertEquals(FINGERPRINT_ONLY_CONFIDENCE, merged.single().confidence)
    }

    @Test
    fun repo_named_like_the_package_ending_comes_first_when_the_label_differs() {
        val merged =
            mergeMatchSuggestions(
                candidate(appLabel = "App Updater", packageName = "dev.bikram.obtainx"),
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "ObtainX", 0.92, RepoMatchSource.FINGERPRINT),
                ),
            )

        assertEquals(listOf("ObtainX", "FilePipe"), merged.map { it.repo })
    }

    @Test
    fun name_match_never_outranks_a_higher_confidence() {
        val merged =
            mergeMatchSuggestions(
                candidate(appLabel = "ObtainX", packageName = "dev.bikram.obtainx"),
                listOf(
                    suggestion("bikram-agarwal", "ObtainX", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "FilePipe", 0.7, RepoMatchSource.FORGEJO_SEARCH),
                ),
            )

        assertEquals(listOf("FilePipe", "ObtainX"), merged.map { it.repo })
    }

    @Test
    fun generic_package_ending_is_not_a_name_match() {
        listOf("app", "android", "debug", "dev", "free", "fdroid", "github").forEach { ending ->
            val merged =
                mergeMatchSuggestions(
                    candidate(appLabel = "Obtainium", packageName = "dev.imranr.obtainium.$ending"),
                    listOf(
                        suggestion("ImranR98", ending, 0.92, RepoMatchSource.FINGERPRINT),
                        suggestion("ImranR98", "Obtainium", 0.92, RepoMatchSource.FINGERPRINT),
                    ),
                )

            assertEquals(listOf("Obtainium", ending), merged.map { it.repo })
        }
    }

    @Test
    fun names_without_letters_or_digits_never_match() {
        val merged =
            mergeMatchSuggestions(
                candidate(appLabel = "+++", packageName = "dev.bikram._"),
                listOf(
                    suggestion("bikram-agarwal", "FilePipe", 0.92, RepoMatchSource.FINGERPRINT),
                    suggestion("bikram-agarwal", "-", 0.92, RepoMatchSource.FINGERPRINT),
                ),
            )

        assertEquals(listOf("FilePipe", "-"), merged.map { it.repo })
    }

    private fun candidate(
        appLabel: String = "ObtainX",
        packageName: String = "dev.bikram.obtainx",
    ): ExternalAppCandidate =
        ExternalAppCandidate(
            packageName = packageName,
            appLabel = appLabel,
            versionName = "1.0.0",
            versionCode = 1L,
            signingFingerprint = "AA:BB:CC",
            installerKind = InstallerKind.SIDELOAD,
            manifestHint = null,
            firstSeenAt = 0L,
        )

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
