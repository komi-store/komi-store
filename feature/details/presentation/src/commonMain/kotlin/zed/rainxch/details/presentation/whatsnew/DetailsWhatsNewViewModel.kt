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
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.model.WhatsNewError
import zed.rainxch.details.presentation.model.WhatsNewReleaseUi

class DetailsWhatsNewViewModel(
    private val repositoryId: Long,
    private val owner: String,
    private val repo: String,
    private val sourceHost: String?,
    private val detailsRepository: DetailsRepository,
    private val translationRepository: TranslationRepository,
    private val externalScope: CoroutineScope? = null,
) : ViewModel() {
    private val scope: CoroutineScope
        get() = externalScope ?: viewModelScope

    private val _state =
        MutableStateFlow(
            DetailsWhatsNewState(deviceLanguageCode = translationRepository.getDeviceLanguageCode()),
        )
    val state = _state.asStateFlow()

    private var rawReleases: List<GithubRelease> = emptyList()
    private val releaseTranslations = mutableMapOf<Long, TranslationState>()
    private val releaseTranslationErrors = mutableMapOf<Long, WhatsNewError.TranslationFailed>()
    private val translationJobs = mutableMapOf<Long, Job>()
    private var loadJob: Job? = null

    init {
        load()
    }

    fun onAction(action: DetailsWhatsNewAction) {
        when (action) {
            DetailsWhatsNewAction.Retry -> retry()
            is DetailsWhatsNewAction.TranslateRelease -> translate(action.releaseId, action.targetLanguageCode)
            is DetailsWhatsNewAction.ToggleReleaseTranslation -> toggleTranslation(action.releaseId)
            is DetailsWhatsNewAction.ClearReleaseTranslation -> clearTranslation(action.releaseId)
            is DetailsWhatsNewAction.ShowLanguagePicker -> showLanguagePicker(action.releaseId)
            DetailsWhatsNewAction.DismissLanguagePicker -> dismissLanguagePicker()
            is DetailsWhatsNewAction.OnLanguageQueryChange -> onLanguageQueryChange(action.query)
        }
    }

    private fun retry() {
        translationJobs.values.forEach { it.cancel() }
        translationJobs.clear()
        releaseTranslations.clear()
        releaseTranslationErrors.clear()
        load()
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

    private fun showLanguagePicker(releaseId: Long?) {
        _state.update {
            it.copy(
                isLanguagePickerVisible = true,
                languagePickerReleaseId = releaseId ?: it.activeTranslationReleaseId,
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

    private fun load() {
        loadJob?.cancel()
        loadJob =
            scope.launch {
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
                    _state.update { it.copy(isLoading = false, repoName = resolved.name, loadError = null) }
                    rebuild()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    _state.update { it.copy(isLoading = false, loadError = WhatsNewError.LoadFailed) }
                }
            }
    }

    private fun rebuild() {
        val targetCode = _state.value.selectedTargetLanguageCode
        val targetDisplayName =
            targetCode?.let { code ->
                SupportedLanguages.all.firstOrNull { it.code == code }?.displayName
            }
        val activeId = rawReleases.firstOrNull { !it.description.isNullOrBlank() }?.id
        val activeTranslation =
            activeId?.let { releaseTranslations[it] }
                ?: TranslationState(
                    targetLanguageCode = targetCode,
                    targetLanguageDisplayName = targetDisplayName,
                )
        val activeError = activeId?.let { releaseTranslationErrors[it] }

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

        _state.update {
            it.copy(
                releases = releases,
                activeTranslationReleaseId = activeId,
                translation = activeTranslation,
                activeTranslationError = activeError,
            )
        }
    }
}
