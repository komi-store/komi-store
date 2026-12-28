package zed.rainxch.details.presentation.whatsnew

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.model.WhatsNewError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DetailsWhatsNewViewModelTest {
    @Test
    fun initial_load_populates_releases_and_targets_latest_release_with_notes() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 3L, tagName = "v2.0.0", description = "Latest notes"),
                        release(id = 2L, tagName = "v1.9.0", description = "Older notes"),
                        release(id = 1L, tagName = "v1.8.0", description = "   "),
                    )
                val vm = createViewModel(releases = releases, scope = scope)

                val state = vm.state.value
                assertFalse(state.isLoading)
                assertNull(state.loadError)
                assertEquals("demo-app", state.repoName)
                assertEquals(3, state.releases.size)
                assertEquals(3L, state.activeTranslationReleaseId)
                assertTrue(state.releases[0].hasNotes)
                assertTrue(state.releases[1].hasNotes)
                assertFalse(state.releases[2].hasNotes)
                assertNull(state.releases[2].body)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun initial_load_targets_older_release_when_latest_has_no_notes() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = null),
                        release(id = 1L, tagName = "v1.9.0", description = "Older notes"),
                    )
                val vm = createViewModel(releases = releases, scope = scope)

                val state = vm.state.value
                assertEquals(1L, state.activeTranslationReleaseId)
                assertFalse(state.releases[0].hasNotes)
                assertTrue(state.releases[1].hasNotes)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun load_failure_sets_typed_load_error_and_retry_recovers() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val detailsRepo = FakeDetailsRepository(releases = listOf(release(1L, "v1.0.0", "Notes")))
                detailsRepo.failNextReleasesLoad = true
                val vm =
                    DetailsWhatsNewViewModel(
                        repositoryId = 42L,
                        owner = "komi",
                        repo = "demo-app",
                        sourceHost = null,
                        detailsRepository = detailsRepo,
                        translationRepository = FakeTranslationRepository(),
                        externalScope = scope,
                    )

                assertEquals(WhatsNewError.LoadFailed, vm.state.value.loadError)
                assertFalse(vm.state.value.isLoading)

                vm.onAction(DetailsWhatsNewAction.Retry)

                assertNull(vm.state.value.loadError)
                assertEquals(1, vm.state.value.releases.size)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun translating_older_release_updates_only_that_release_and_preserves_others() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "New features"),
                        release(id = 1L, tagName = "v1.9.0", description = "Bug fixes"),
                    )
                val translator =
                    FakeTranslationRepository(
                        onTranslate = { text, target ->
                            TranslationResult(
                                translatedText = "[$target] $text",
                                detectedSourceLanguage = "en",
                            )
                        },
                    )
                val vm = createViewModel(releases = releases, translator = translator, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "de"))

                val state = vm.state.value
                val latest = state.releases[0]
                val older = state.releases[1]
                assertEquals("New features", latest.body)
                assertNull(latest.translation.translatedText)
                assertEquals("[de] Bug fixes", older.body)
                assertTrue(older.translation.isShowingTranslation)
                assertEquals("de", older.translation.targetLanguageCode)
                assertEquals("German", older.translation.targetLanguageDisplayName)
                assertEquals("en", older.translation.detectedSourceLanguage)
                assertEquals("de", state.selectedTargetLanguageCode)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun toggling_older_release_translation_switches_between_translated_and_original_text() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "Latest"),
                        release(id = 1L, tagName = "v1.9.0", description = "Original older notes"),
                    )
                val vm = createViewModel(releases = releases, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "fr"))
                assertEquals(
                    "[fr] Original older notes",
                    vm.state.value.releases[1]
                        .body,
                )
                assertTrue(
                    vm.state.value.releases[1]
                        .translation.isShowingTranslation,
                )

                vm.onAction(DetailsWhatsNewAction.ToggleReleaseTranslation(releaseId = 1L))
                assertEquals(
                    "Original older notes",
                    vm.state.value.releases[1]
                        .body,
                )
                assertFalse(
                    vm.state.value.releases[1]
                        .translation.isShowingTranslation,
                )

                vm.onAction(DetailsWhatsNewAction.ToggleReleaseTranslation(releaseId = 1L))
                assertEquals(
                    "[fr] Original older notes",
                    vm.state.value.releases[1]
                        .body,
                )
                assertTrue(
                    vm.state.value.releases[1]
                        .translation.isShowingTranslation,
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun clearing_older_release_translation_removes_only_that_release_translation() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "Latest"),
                        release(id = 1L, tagName = "v1.9.0", description = "Older"),
                    )
                val vm = createViewModel(releases = releases, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 2L, targetLanguageCode = "es"))
                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "es"))
                assertEquals(
                    "[es] Latest",
                    vm.state.value.releases[0]
                        .body,
                )
                assertEquals(
                    "[es] Older",
                    vm.state.value.releases[1]
                        .body,
                )

                vm.onAction(DetailsWhatsNewAction.ClearReleaseTranslation(releaseId = 1L))

                assertEquals(
                    "[es] Latest",
                    vm.state.value.releases[0]
                        .body,
                )
                assertEquals(
                    "Older",
                    vm.state.value.releases[1]
                        .body,
                )
                assertEquals(
                    TranslationState(),
                    vm.state.value.releases[1]
                        .translation,
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun clearing_in_flight_translation_cancels_the_job_and_resets_state() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val gate = CompletableDeferred<TranslationResult>()
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "Latest"),
                        release(id = 1L, tagName = "v1.9.0", description = "Older"),
                    )
                val translator = FakeTranslationRepository(onTranslate = { _, _ -> gate.await() })
                val vm = createViewModel(releases = releases, translator = translator, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "ja"))
                assertTrue(
                    vm.state.value.releases[1]
                        .translation.isTranslating,
                )

                vm.onAction(DetailsWhatsNewAction.ClearReleaseTranslation(releaseId = 1L))
                assertFalse(
                    vm.state.value.releases[1]
                        .translation.isTranslating,
                )
                assertEquals(
                    TranslationState(),
                    vm.state.value.releases[1]
                        .translation,
                )

                gate.complete(TranslationResult("should be ignored", "en"))
                assertEquals(
                    "Older",
                    vm.state.value.releases[1]
                        .body,
                )
                assertNull(
                    vm.state.value.releases[1]
                        .translation.translatedText,
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun translation_failure_on_older_release_sets_typed_error_and_retry_clears_it() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "Latest"),
                        release(id = 1L, tagName = "v1.9.0", description = "Older"),
                    )
                var shouldFail = true
                val translator =
                    FakeTranslationRepository(
                        onTranslate = { text, target ->
                            if (shouldFail) error("offline")
                            TranslationResult("[$target] $text", "en")
                        },
                    )
                val vm = createViewModel(releases = releases, translator = translator, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "fr"))

                val failedOlder = vm.state.value.releases[1]
                assertFalse(failedOlder.translation.isTranslating)
                assertEquals(WhatsNewError.TranslationFailed, failedOlder.translationError)
                assertEquals("Older", failedOlder.body)

                shouldFail = false
                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "fr"))

                val retriedOlder = vm.state.value.releases[1]
                assertNull(retriedOlder.translationError)
                assertEquals("[fr] Older", retriedOlder.body)
                assertTrue(retriedOlder.translation.isShowingTranslation)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun language_picker_opens_for_specific_release_filters_and_dismisses() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 2L, tagName = "v2.0.0", description = "Latest"),
                        release(id = 1L, tagName = "v1.9.0", description = "Older"),
                    )
                val vm = createViewModel(releases = releases, scope = scope)

                vm.onAction(DetailsWhatsNewAction.ShowLanguagePicker(releaseId = 1L))
                assertTrue(vm.state.value.isLanguagePickerVisible)
                assertEquals(1L, vm.state.value.languagePickerReleaseId)

                vm.onAction(DetailsWhatsNewAction.OnLanguageQueryChange("jap"))
                assertEquals(
                    listOf("ja"),
                    vm.state.value.filteredLanguages
                        .map { it.code },
                )

                vm.onAction(DetailsWhatsNewAction.DismissLanguagePicker)
                assertFalse(vm.state.value.isLanguagePickerVisible)
                assertNull(vm.state.value.languagePickerReleaseId)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun translating_release_without_notes_is_a_noop() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val releases =
                    listOf(
                        release(id = 1L, tagName = "v1.0.0", description = "  "),
                    )
                var calls = 0
                val translator =
                    FakeTranslationRepository(
                        onTranslate = { text, target ->
                            calls++
                            TranslationResult("[$target] $text", "en")
                        },
                    )
                val vm = createViewModel(releases = releases, translator = translator, scope = scope)

                vm.onAction(DetailsWhatsNewAction.TranslateRelease(releaseId = 1L, targetLanguageCode = "de"))

                assertEquals(0, calls)
                assertEquals(
                    TranslationState(),
                    vm.state.value.releases[0]
                        .translation,
                )
            } finally {
                scope.cancel()
            }
        }

    private fun createViewModel(
        releases: List<GithubRelease>,
        translator: TranslationRepository = FakeTranslationRepository(),
        scope: CoroutineScope,
    ): DetailsWhatsNewViewModel =
        DetailsWhatsNewViewModel(
            repositoryId = 42L,
            owner = "komi",
            repo = "demo-app",
            sourceHost = null,
            detailsRepository = FakeDetailsRepository(releases = releases),
            translationRepository = translator,
            externalScope = scope,
        )

    private fun release(
        id: Long,
        tagName: String,
        description: String?,
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tagName,
            name = null,
            publishedAt = "2026-01-01T00:00:00Z",
            description = description,
            assets = emptyList(),
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
        )

    private class FakeTranslationRepository(
        private val deviceLang: String = "en",
        private val onTranslate: suspend (String, String) -> TranslationResult = { text, target ->
            TranslationResult(translatedText = "[$target] $text", detectedSourceLanguage = "en")
        },
    ) : TranslationRepository {
        override suspend fun translate(
            text: String,
            targetLanguage: String,
            sourceLanguage: String,
        ): TranslationResult = onTranslate(text, targetLanguage)

        override fun getDeviceLanguageCode(): String = deviceLang
    }

    private class FakeDetailsRepository(
        private val releases: List<GithubRelease>,
    ) : DetailsRepository {
        var failNextReleasesLoad = false

        private val summary =
            GithubRepoSummary(
                id = 42L,
                name = "demo-app",
                fullName = "komi/demo-app",
                owner = GithubUser(id = 1L, login = "komi", avatarUrl = "", htmlUrl = ""),
                description = null,
                defaultBranch = "main",
                htmlUrl = "https://github.com/komi/demo-app",
                stargazersCount = 10,
                forksCount = 2,
                language = "Kotlin",
                topics = null,
                releasesUrl = "",
                updatedAt = "2026-01-01T00:00:00Z",
            )

        override suspend fun getRepositoryById(id: Long): GithubRepoSummary = summary

        override suspend fun getRepositoryByOwnerAndName(
            owner: String,
            name: String,
            sourceHost: String?,
        ): GithubRepoSummary = summary

        override suspend fun refreshRepository(
            owner: String,
            name: String,
        ): GithubRepoSummary = summary

        override suspend fun getLatestPublishedRelease(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): GithubRelease? = releases.firstOrNull()

        override suspend fun getAllReleases(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
            bypassCache: Boolean,
            allowStale: Boolean,
            preferDirectSource: Boolean,
        ): List<GithubRelease> {
            if (failNextReleasesLoad) {
                failNextReleasesLoad = false
                error("network error")
            }
            return releases
        }

        override suspend fun getCachedReleases(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): CachedReleases? = null

        override suspend fun getReadme(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): Triple<String, String?, String>? = null

        override suspend fun getRepoStats(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): RepoStats = RepoStats(stars = 10, forks = 2, openIssues = 0)

        override suspend fun getUserProfile(username: String): GithubUserProfile =
            GithubUserProfile(
                id = 1L,
                login = username,
                name = username,
                bio = null,
                avatarUrl = "",
                htmlUrl = "",
                followers = 0,
                following = 0,
                publicRepos = 0,
                location = null,
                company = null,
                blog = null,
                twitterUsername = null,
            )

        override suspend fun checkAttestations(
            owner: String,
            repo: String,
            sha256Digest: String,
        ): Boolean = false

        override suspend fun fetchRawMarkdown(url: String): String? = null
    }
}
