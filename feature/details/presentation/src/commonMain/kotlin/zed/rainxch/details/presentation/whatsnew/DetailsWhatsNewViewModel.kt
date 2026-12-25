package zed.rainxch.details.presentation.whatsnew

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.model.WhatsNewReleaseUi
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.no_release_notes
import zed.rainxch.githubstore.core.presentation.res.translation_failed

class DetailsWhatsNewViewModel(
    args: GithubStoreGraph.DetailsWhatsNewScreen,
    private val detailsRepository: DetailsRepository,
    private val translationRepository: TranslationRepository,
) : ViewModel() {
    private val repositoryId: Long = args.repositoryId
    private val owner: String = args.owner
    private val repo: String = args.repo
    private val sourceHost: String? = args.sourceHost

    internal constructor(
        repositoryId: Long,
        owner: String,
        repo: String,
        sourceHost: String?,
        detailsRepository: DetailsRepository,
        translationRepository: TranslationRepository,
    ) : this(
        args =
            GithubStoreGraph.DetailsWhatsNewScreen(
                repositoryId = repositoryId,
                owner = owner,
                repo = repo,
                sourceHost = sourceHost,
            ),
        detailsRepository = detailsRepository,
        translationRepository = translationRepository,
    )

    val sceneTicket: SceneTicket =
        SceneTicket(
            slot = SceneSlot.DetailPane,
            contentKey = "whatsnew|$repositoryId|$owner|$repo|${sourceHost.orEmpty()}",
        )
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state =
        MutableStateFlow(
            DetailsWhatsNewState(deviceLanguageCode = translationRepository.getDeviceLanguageCode()),
        )
    val state = _state.asStateFlow()

    private var rawReleases: List<GithubRelease> = emptyList()
    private var noReleaseNotes: String = ""
    private var loadJob: Job? = null
    private var translateJob: Job? = null

    init {
        retry()
    }

    fun retry() {
        loadJob?.cancel()
        loadJob =
            sceneScope.launchWhatsNewLoad(
                repositoryId = repositoryId,
                owner = owner,
                repo = repo,
                sourceHost = sourceHost,
                detailsRepository = detailsRepository,
                state = _state,
                resolveNoReleaseNotes = {
                    if (noReleaseNotes.isBlank()) noReleaseNotes = getString(Res.string.no_release_notes)
                    noReleaseNotes
                },
                onReleasesLoaded = { rawReleases = it },
            )
    }

    fun onSceneEntered() {
        val current = _state.value
        val needsReload =
            rawReleases.isEmpty() &&
                current.repoName.isEmpty() &&
                current.errorMessage == null &&
                loadJob?.isActive != true
        if (needsReload) {
            retry()
        }
    }

    fun cancelExclusiveReads() {
        loadJob?.cancel()
        loadJob = null
        translateJob?.cancel()
        translateJob = null
        _state.update { current ->
            current.copy(
                isLoading = false,
                translation = current.translation.copy(isTranslating = false),
            )
        }
    }

    fun translate(targetLanguageCode: String) {
        val body = rawReleases.firstOrNull()?.description.orEmpty()
        if (body.isBlank()) return
        translateJob?.cancel()
        val displayName = SupportedLanguages.all.firstOrNull { it.code == targetLanguageCode }?.displayName
        _state.update {
            it.copy(
                translation =
                    it.translation.copy(
                        isTranslating = true,
                        targetLanguageCode = targetLanguageCode,
                        targetLanguageDisplayName = displayName,
                        error = null,
                    ),
            )
        }
        translateJob =
            sceneScope.launch {
                try {
                    val result = translationRepository.translate(body, targetLanguageCode)
                    _state.update {
                        val updated =
                            it.copy(
                                translation =
                                    it.translation.copy(
                                        isTranslating = false,
                                        translatedText = result.translatedText,
                                        isShowingTranslation = true,
                                        detectedSourceLanguage = result.detectedSourceLanguage,
                                        error = null,
                                    ),
                            )
                        updated.copy(releases = buildWhatsNewReleases(rawReleases, updated.translation, noReleaseNotes))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update {
                        it.copy(
                            translation =
                                it.translation.copy(
                                    isTranslating = false,
                                    error = getString(Res.string.translation_failed),
                                ),
                        )
                    }
                }
            }
    }

    fun toggleTranslation() {
        _state.update {
            val updated =
                it.copy(
                    translation =
                        it.translation.copy(
                            isShowingTranslation = !it.translation.isShowingTranslation,
                        ),
                )
            updated.copy(releases = buildWhatsNewReleases(rawReleases, updated.translation, noReleaseNotes))
        }
    }

    fun clearTranslation() {
        translateJob?.cancel()
        _state.update {
            val updated = it.copy(translation = TranslationState())
            updated.copy(releases = buildWhatsNewReleases(rawReleases, updated.translation, noReleaseNotes))
        }
    }

    fun showLanguagePicker() {
        _state.update {
            it.copy(
                isLanguagePickerVisible = true,
                languagePickerQuery = "",
                filteredLanguages = SupportedLanguages.all.toImmutableList(),
            )
        }
    }

    fun dismissLanguagePicker() {
        _state.update { it.copy(isLanguagePickerVisible = false) }
    }

    fun onLanguageQueryChange(query: String) {
        val filtered =
            if (query.isBlank()) {
                SupportedLanguages.all
            } else {
                SupportedLanguages.all.filter {
                    it.displayName.contains(query, ignoreCase = true) ||
                        it.code.contains(query, ignoreCase = true)
                }
            }
        _state.update { it.copy(languagePickerQuery = query, filteredLanguages = filtered.toImmutableList()) }
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
        translateJob?.cancel()
    }
}

@Suppress("LongParameterList")
private fun CoroutineScope.launchWhatsNewLoad(
    repositoryId: Long,
    owner: String,
    repo: String,
    sourceHost: String?,
    detailsRepository: DetailsRepository,
    state: MutableStateFlow<DetailsWhatsNewState>,
    resolveNoReleaseNotes: suspend () -> String,
    onReleasesLoaded: (List<GithubRelease>) -> Unit,
): Job =
    launch {
        state.update { it.copy(isLoading = true, errorMessage = null) }
        val emptyNotesLabel = resolveNoReleaseNotes()
        try {
            val resolved =
                if (owner.isNotBlank() && repo.isNotBlank()) {
                    detailsRepository.getRepositoryByOwnerAndName(owner, repo, sourceHost)
                } else {
                    detailsRepository.getRepositoryById(repositoryId)
                }
            val releases =
                detailsRepository.getAllReleases(
                    owner = resolved.owner.login,
                    repo = resolved.name,
                    defaultBranch = resolved.defaultBranch,
                    sourceHost = sourceHost,
                )
            onReleasesLoaded(releases)
            state.update {
                it.copy(
                    isLoading = false,
                    repoName = resolved.name,
                    releases = buildWhatsNewReleases(releases, it.translation, emptyNotesLabel),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            state.update { it.copy(isLoading = false, errorMessage = getString(Res.string.failed_to_load)) }
        }
    }

private fun buildWhatsNewReleases(
    rawReleases: List<GithubRelease>,
    translation: TranslationState,
    noReleaseNotes: String,
) = rawReleases
    .mapIndexed { index, release ->
        val isLatest = index == 0
        val translated =
            translation.translatedText
                ?.takeIf { isLatest && translation.isShowingTranslation }
        val body =
            translated
                ?: release.description?.takeIf { it.isNotBlank() }
                ?: noReleaseNotes
        WhatsNewReleaseUi(
            id = release.id,
            tagName = release.tagName,
            publishedDate = formatIsoDateOrRaw(release.publishedAt),
            body = body,
        )
    }.toImmutableList()
