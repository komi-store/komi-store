package zed.rainxch.details.presentation.about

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
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.utils.deviceTranslationTarget
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.translation_failed

@Suppress("TooManyFunctions")
class DetailsAboutViewModel(
    args: GithubStoreGraph.DetailsAboutScreen,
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
            GithubStoreGraph.DetailsAboutScreen(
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
            contentKey = "about|$repositoryId|$owner|$repo|${sourceHost.orEmpty()}",
        )
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state =
        MutableStateFlow(
            DetailsAboutState(deviceLanguageCode = deviceTranslationTarget(translationRepository.getDeviceLanguageCode())),
        )
    val state = _state.asStateFlow()

    private var loadJob: Job? = null
    private var translateJob: Job? = null
    private var translatedOpeningId: Long? = null

    init {
        retry()
    }

    fun retry() {
        loadJob?.cancel()
        loadJob =
            sceneScope.launchAboutLoad(
                repositoryId = repositoryId,
                owner = owner,
                repo = repo,
                sourceHost = sourceHost,
                detailsRepository = detailsRepository,
                state = _state,
            )
    }

    fun onSceneEntered() {
        val current = _state.value
        val needsReload =
            current.readmeMarkdown.isEmpty() &&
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

    // Once per opening: after a rotation the user may have cancelled. Next to Details in the
    // two-pane layout this view model outlives the page, so a flag alone would block the next one.
    fun translateOnOpen(
        openingId: Long,
        targetLanguageCode: String,
    ) {
        if (openingId == translatedOpeningId || _state.value.readmeMarkdown.isBlank()) return
        translatedOpeningId = openingId
        translate(targetLanguageCode)
    }

    fun translate(targetLanguageCode: String) {
        val markdown = _state.value.readmeMarkdown
        if (markdown.isBlank()) return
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
                    val result = translationRepository.translate(markdown, targetLanguageCode)
                    _state.update {
                        it
                            .copy(
                                translation =
                                    it.translation.copy(
                                        isTranslating = false,
                                        translatedText = result.translatedText,
                                        isShowingTranslation = true,
                                        detectedSourceLanguage = result.detectedSourceLanguage,
                                        error = null,
                                    ),
                            ).withDisplayedMarkdown()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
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
            it
                .copy(
                    translation =
                        it.translation.copy(
                            isShowingTranslation = !it.translation.isShowingTranslation,
                        ),
                ).withDisplayedMarkdown()
        }
    }

    fun clearTranslation() {
        translateJob?.cancel()
        _state.update {
            it.copy(translation = TranslationState()).withDisplayedMarkdown()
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
private fun CoroutineScope.launchAboutLoad(
    repositoryId: Long,
    owner: String,
    repo: String,
    sourceHost: String?,
    detailsRepository: DetailsRepository,
    state: MutableStateFlow<DetailsAboutState>,
): Job =
    launch {
        state.update { it.copy(isLoading = true, errorMessage = null) }
        try {
            val resolved =
                if (owner.isNotBlank() && repo.isNotBlank()) {
                    detailsRepository.getRepositoryByOwnerAndName(owner, repo, sourceHost)
                } else {
                    detailsRepository.getRepositoryById(repositoryId)
                }
            val readme =
                detailsRepository.getReadme(
                    owner = resolved.owner.login,
                    repo = resolved.name,
                    defaultBranch = resolved.defaultBranch,
                    sourceHost = sourceHost,
                )
            state.update {
                it
                    .copy(
                        isLoading = false,
                        repoName = resolved.name,
                        readmeMarkdown = readme?.first.orEmpty(),
                        readmeLanguage = readme?.second,
                    ).withDisplayedMarkdown()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            state.update { it.copy(isLoading = false, errorMessage = getString(Res.string.failed_to_load)) }
        }
    }

private fun DetailsAboutState.withDisplayedMarkdown(): DetailsAboutState {
    val displayed =
        if (translation.isShowingTranslation && translation.translatedText != null) {
            translation.translatedText
        } else {
            readmeMarkdown
        }
    return copy(displayedMarkdown = displayed)
}
