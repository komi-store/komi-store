package zed.rainxch.details.presentation.markdownviewer

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.components.markdown.splitMarkdownIntoRenderBlocks
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.TranslationState
import zed.rainxch.details.presentation.utils.deviceTranslationTarget
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.translation_failed

private const val RENDER_ENTER_DELAY_MS = 350L

class MarkdownViewerViewModel(
    savedStateHandle: SavedStateHandle,
    private val detailsRepository: DetailsRepository,
    private val translationRepository: TranslationRepository,
) : ViewModel() {
    @Suppress("VisibleForTests")
    internal constructor(
        url: String,
        detailsRepository: DetailsRepository,
        translationRepository: TranslationRepository,
    ) : this(
        savedStateHandle = SavedStateHandle().apply { set("url", url) },
        detailsRepository = detailsRepository,
        translationRepository = translationRepository,
    )

    private val url: String =
        savedStateHandle.toRoute<GithubStoreGraph.MarkdownViewerScreen>().url

    val sceneTicket: SceneTicket = SceneTicket(SceneSlot.StackScreen, "markdown:$url:${hashCode()}")
    private val sceneScope: CoroutineScope
        get() = CoroutineScope(viewModelScope.coroutineContext + RequestResidencyElement(RequestResidency.SceneBound(sceneTicket)))
    private val _state =
        MutableStateFlow(
            MarkdownViewerState(
                url = url,
                filename = url.substringAfterLast("/", "Document").substringBefore("?"),
                deviceLanguageCode = deviceTranslationTarget(translationRepository.getDeviceLanguageCode()),
            ),
        )
    val state = _state.asStateFlow()

    private var loadJob: Job? = null
    private var translateJob: Job? = null
    private var renderJob: Job? = null

    init {
        load()
    }

    fun retry() {
        load()
    }

    fun translate(targetLanguageCode: String) {
        val markdown = _state.value.markdown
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
                    }
                    recompose()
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
            it.copy(
                translation =
                    it.translation.copy(
                        isShowingTranslation = !it.translation.isShowingTranslation,
                    ),
            )
        }
        recompose()
    }

    fun clearTranslation() {
        translateJob?.cancel()
        _state.update {
            it.copy(translation = TranslationState())
        }
        recompose()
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

    private fun load() {
        loadJob?.cancel()
        loadJob =
            sceneScope.launch {
                _state.update { it.copy(isLoading = true, errorMessage = null) }
                try {
                    val rawMarkdown = detailsRepository.fetchRawMarkdown(url)
                    if (rawMarkdown != null) {
                        _state.update {
                            it.copy(
                                isLoading = false,
                                markdown = rawMarkdown,
                            )
                        }
                        recompose()
                    } else {
                        _state.update { it.copy(isLoading = false, errorMessage = getString(Res.string.failed_to_load)) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(isLoading = false, errorMessage = getString(Res.string.failed_to_load)) }
                }
            }
    }

    override fun onCleared() {
        loadJob?.cancel()
        translateJob?.cancel()
        renderJob?.cancel()
    }

    private fun recompose() {
        renderJob?.cancel()
        renderJob =
            sceneScope.launch {
                val translation = _state.value.translation
                val displayed =
                    if (translation.isShowingTranslation && translation.translatedText != null) {
                        translation.translatedText
                    } else {
                        _state.value.markdown
                    }
                val chunks =
                    if (displayed.isEmpty()) {
                        persistentListOf()
                    } else {
                        withContext(Dispatchers.Default) { splitMarkdownIntoRenderBlocks(displayed) }
                    }
                _state.update {
                    it.copy(markdownChunks = chunks, isReadyToRender = false)
                }
                if (displayed.isNotEmpty()) {
                    delay(RENDER_ENTER_DELAY_MS)
                    _state.update { it.copy(isReadyToRender = true) }
                }
            }
    }
}
