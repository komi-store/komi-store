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
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.userRetryIf
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.model.WhatsNewError
import zed.rainxch.details.presentation.model.WhatsNewReleaseUi
import zed.rainxch.details.presentation.utils.deviceTranslationTarget

@Suppress("TooManyFunctions")
class DetailsWhatsNewViewModel(
    args: GithubStoreGraph.DetailsWhatsNewScreen,
    private val detailsRepository: DetailsRepository,
    private val translationRepository: TranslationRepository,
    private val externalScope: CoroutineScope? = null,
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
        externalScope: CoroutineScope? = null,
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
        externalScope = externalScope,
    )

    val sceneTicket: SceneTicket =
        SceneTicket(
            slot = SceneSlot.DetailPane,
            contentKey = "whatsnew|$repositoryId|$owner|$repo|${sourceHost.orEmpty()}",
        )
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val scope: CoroutineScope
        get() = externalScope ?: sceneScope

    private val _state =
        MutableStateFlow(
            DetailsWhatsNewState(deviceLanguageCode = deviceTranslationTarget(translationRepository.getDeviceLanguageCode())),
        )
    val state = _state.asStateFlow()

    private var rawReleases: List<GithubRelease> = emptyList()
    private val releaseTranslations = mutableMapOf<Long, TranslationState>()
    private val releaseTranslationErrors = mutableMapOf<Long, WhatsNewError.TranslationFailed>()
    private val translationJobs = mutableMapOf<Long, Job>()
    private var loadJob: Job? = null

    init {
        retry()
    }

    fun onAction(action: DetailsWhatsNewAction) {
        when (action) {
            DetailsWhatsNewAction.Retry -> retry(isRetry = true)
            is DetailsWhatsNewAction.TranslateRelease -> translate(action.releaseId, action.targetLanguageCode)
            is DetailsWhatsNewAction.ToggleReleaseTranslation -> toggleTranslation(action.releaseId)
            is DetailsWhatsNewAction.ClearReleaseTranslation -> clearTranslation(action.releaseId)
            is DetailsWhatsNewAction.ShowLanguagePicker -> showLanguagePicker(action.releaseId)
            DetailsWhatsNewAction.DismissLanguagePicker -> dismissLanguagePicker()
            is DetailsWhatsNewAction.OnLanguageQueryChange -> onLanguageQueryChange(action.query)
        }
    }

    fun onSceneEntered() {
        val current = _state.value
        val needsReload =
            rawReleases.isEmpty() &&
                current.repoName.isEmpty() &&
                current.loadError == null &&
                loadJob?.isActive != true
        if (needsReload) {
            retry()
        }
    }

    fun cancelExclusiveReads() {
        loadJob?.cancel()
        loadJob = null
        translationJobs.values.forEach { it.cancel() }
        translationJobs.clear()
        releaseTranslations.entries.forEach { (id, state) ->
            if (state.isTranslating) {
                releaseTranslations[id] = state.copy(isTranslating = false)
            }
        }
        _state.update { it.copy(isLoading = false) }
        rebuild()
    }

    private fun retry(isRetry: Boolean = false) {
        translationJobs.values.forEach { it.cancel() }
        translationJobs.clear()
        releaseTranslations.clear()
        releaseTranslationErrors.clear()
        load(isRetry)
    }

    private fun translate(
        releaseId: Long,
        targetLanguageCode: String,
    ) {
        val body =
            rawReleases
                .firstOrNull { it.id == releaseId }
                ?.description
                ?.takeIf { it.isNotBlank() }
                ?: return
        val displayName = SupportedLanguages.all.firstOrNull { it.code == targetLanguageCode }?.displayName

        translationJobs.remove(releaseId)?.cancel()
        releaseTranslationErrors.remove(releaseId)
        releaseTranslations[releaseId] =
            (releaseTranslations[releaseId] ?: TranslationState()).copy(
                isTranslating = true,
                targetLanguageCode = targetLanguageCode,
                targetLanguageDisplayName = displayName,
                error = null,
            )
        _state.update { it.copy(selectedTargetLanguageCode = targetLanguageCode) }
        rebuild()

        val job =
            scope.launch {
                try {
                    val result = translationRepository.translate(body, targetLanguageCode)
                    releaseTranslations[releaseId] =
                        (releaseTranslations[releaseId] ?: TranslationState()).copy(
                            isTranslating = false,
                            translatedText = result.translatedText,
                            isShowingTranslation = true,
                            targetLanguageCode = targetLanguageCode,
                            targetLanguageDisplayName = displayName,
                            detectedSourceLanguage = result.detectedSourceLanguage,
                            error = null,
                        )
                    releaseTranslationErrors.remove(releaseId)
                    rebuild()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    releaseTranslations[releaseId] =
                        (releaseTranslations[releaseId] ?: TranslationState()).copy(
                            isTranslating = false,
                            error = null,
                        )
                    releaseTranslationErrors[releaseId] = WhatsNewError.TranslationFailed
                    rebuild()
                }
            }
        translationJobs[releaseId] = job
    }

    private fun toggleTranslation(releaseId: Long) {
        val current = releaseTranslations[releaseId] ?: return
        if (current.translatedText == null) return
        releaseTranslations[releaseId] = current.copy(isShowingTranslation = !current.isShowingTranslation)
        rebuild()
    }

    private fun clearTranslation(releaseId: Long) {
        translationJobs.remove(releaseId)?.cancel()
        releaseTranslations.remove(releaseId)
        releaseTranslationErrors.remove(releaseId)
        rebuild()
    }

    private fun showLanguagePicker(releaseId: Long) {
        _state.update {
            it.copy(
                isLanguagePickerVisible = true,
                languagePickerReleaseId = releaseId,
                languagePickerQuery = "",
                filteredLanguages = SupportedLanguages.all.toImmutableList(),
            )
        }
    }

    private fun dismissLanguagePicker() {
        _state.update {
            it.copy(
                isLanguagePickerVisible = false,
                languagePickerReleaseId = null,
            )
        }
    }

    private fun onLanguageQueryChange(query: String) {
        val filtered =
            if (query.isBlank()) {
                SupportedLanguages.all
            } else {
                SupportedLanguages.all.filter {
                    it.displayName.contains(query, ignoreCase = true) ||
                        it.code.contains(query, ignoreCase = true)
                }
            }
        _state.update {
            it.copy(
                languagePickerQuery = query,
                filteredLanguages = filtered.toImmutableList(),
            )
        }
    }

    private fun load(isRetry: Boolean) {
        loadJob?.cancel()
        loadJob =
            scope.launch(userRetryIf(isRetry)) {
                _state.update { it.copy(isLoading = true, loadError = null) }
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
                    rawReleases = releases
                    rebuild()
                    _state.update { it.copy(isLoading = false, repoName = resolved.name, loadError = null) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    _state.update { it.copy(isLoading = false, loadError = WhatsNewError.LoadFailed) }
                }
            }
    }

    private fun rebuild() {
        val releases =
            rawReleases
                .map { release ->
                    val releaseTranslation = releaseTranslations[release.id] ?: TranslationState()
                    val releaseError = releaseTranslationErrors[release.id]
                    val originalBody = release.description?.takeIf { it.isNotBlank() }
                    val translatedBody =
                        releaseTranslation.translatedText
                            ?.takeIf { releaseTranslation.isShowingTranslation }
                    WhatsNewReleaseUi(
                        id = release.id,
                        tagName = release.tagName,
                        publishedDate = formatIsoDateOrRaw(release.publishedAt),
                        body = translatedBody ?: originalBody,
                        hasNotes = originalBody != null,
                        translation = releaseTranslation,
                        translationError = releaseError,
                    )
                }.toImmutableList()

        _state.update { it.copy(releases = releases) }
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
        translationJobs.values.forEach { it.cancel() }
        translationJobs.clear()
    }
}
