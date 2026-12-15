package zed.rainxch.tweaks.presentation.mirror

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.client.request.get
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.fastestReleaseMirror
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_https
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_template
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@Suppress("TooManyFunctions")
class MirrorPickerViewModel(
    private val mirrorRepository: MirrorRepository,
    private val auxClientProvider: DiscoveryAuxClientProvider,
    private val logger: KomiStoreLogger,
) : ViewModel() {
    private val _state = MutableStateFlow(MirrorPickerState())
    val state = _state.asStateFlow()

    private val _events = Channel<MirrorPickerEvent>(capacity = Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var measureJob: Job? = null
    private var pickFastestJob: Job? = null
    private var testConnectionJob: Job? = null
    private var refreshCatalogJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                mirrorRepository.observeCatalog(),
                mirrorRepository.observePreference(),
                mirrorRepository.observeMeasuredLatencies(),
            ) { catalog, pref, latencies ->
                Triple(catalog, pref, latencies)
            }.collect { (catalog, pref, latencies) ->
                _state.update {
                    it.copy(mirrors = catalog, preference = pref, measuredLatencies = latencies)
                }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeRemovedNotices().collect { notice ->
                _events.send(MirrorPickerEvent.MirrorRemovedNotice(notice.displayName))
            }
        }
        refreshCatalogInBackground()
        measureLatencies()
    }

    fun onAction(action: MirrorPickerAction) {
        when (action) {
            MirrorPickerAction.OnNavigateBack -> {}

            is MirrorPickerAction.OnSelectMirror -> {
                selectMirror(action.mirror)
            }

            MirrorPickerAction.OnCustomMirrorClicked -> {
                _state.update {
                    it.copy(
                        isCustomDialogVisible = true,
                        customDraft = "",
                        customDraftError = null,
                    )
                }
            }

            is MirrorPickerAction.OnCustomDraftChanged -> {
                updateDraft(action.value)
            }

            MirrorPickerAction.OnCustomMirrorConfirm -> {
                confirmCustom()
            }

            MirrorPickerAction.OnCustomMirrorDismiss -> {
                _state.update { it.copy(isCustomDialogVisible = false) }
            }

            MirrorPickerAction.OnMeasureLatencies -> {
                measureLatencies(force = true)
            }

            MirrorPickerAction.OnAutoPickFastest -> {
                pickFastest()
            }

            MirrorPickerAction.OnTestConnection -> {
                runTest()
            }

            MirrorPickerAction.OnRefreshCatalog -> {
                refresh()
            }

            MirrorPickerAction.OnDeployYourOwnClicked -> {
                viewModelScope.launch {
                    _events.send(MirrorPickerEvent.OpenUrl("https://github.com/hunshcn/gh-proxy"))
                }
            }
        }
    }

    private fun selectMirror(mirror: MirrorConfig) {
        viewModelScope.launch {
            mirrorRepository.setPreference(preferenceFor(mirror))
        }
    }

    private fun preferenceFor(mirror: MirrorConfig): MirrorPreference =
        if (mirror.id == "direct") {
            MirrorPreference.Direct
        } else {
            MirrorPreference.Selected(mirror.id)
        }

    private fun updateDraft(value: String) {
        val error =
            when {
                value.isBlank() -> null
                !value.startsWith("https://") -> Res.string.mirror_custom_validation_https
                value.split("{url}").size - 1 != 1 -> Res.string.mirror_custom_validation_template
                else -> null
            }
        _state.update { it.copy(customDraft = value, customDraftError = error) }
    }

    private fun confirmCustom() {
        val draft = state.value.customDraft
        val error = state.value.customDraftError
        if (draft.isBlank() || error != null) return
        viewModelScope.launch {
            mirrorRepository.setPreference(MirrorPreference.Custom(draft))
            _state.update {
                it.copy(
                    isCustomDialogVisible = false,
                    customDraft = "",
                    customDraftError = null,
                )
            }
        }
    }

    private fun measureLatencies(force: Boolean = false) {
        if (measureJob?.isActive == true || pickFastestJob?.isActive == true) return
        measureJob =
            viewModelScope.launch {
                if (!force && state.value.measuredLatencies.isNotEmpty()) return@launch
                _state.update { it.copy(isMeasuringLatencies = true) }
                try {
                    mirrorRepository.measureLatencies(userInitiated = force)
                } finally {
                    _state.update { it.copy(isMeasuringLatencies = false) }
                }
            }
    }

    private fun pickFastest() {
        // Single-flight Join: share any in-flight pickFastest or initial measureJob without duplicating probes.
        if (pickFastestJob?.isActive == true) return
        val inFlightMeasure = measureJob?.takeIf { it.isActive }
        pickFastestJob =
            viewModelScope.launch {
                val measured =
                    if (inFlightMeasure != null) {
                        inFlightMeasure.join()
                        state.value.measuredLatencies
                    } else {
                        _state.update { it.copy(isMeasuringLatencies = true) }
                        try {
                            mirrorRepository.measureLatencies(userInitiated = true).getOrDefault(emptyMap())
                        } finally {
                            _state.update { it.copy(isMeasuringLatencies = false) }
                        }
                    }
                val fastest = fastestReleaseMirror(state.value.mirrors, measured)
                if (fastest == null) {
                    _events.send(MirrorPickerEvent.NoMirrorResponded)
                    return@launch
                }
                mirrorRepository.setPreference(preferenceFor(fastest.first))
                _events.send(
                    MirrorPickerEvent.FastestMirrorChosen(
                        displayName = fastest.first.name,
                        latencyMs = fastest.second,
                    ),
                )
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTest() {
        testConnectionJob?.cancel()
        testConnectionJob =
            viewModelScope.launch {
                _state.update { it.copy(isTesting = true, testResult = null) }
                val template =
                    when (val pref = state.value.preference) {
                        MirrorPreference.Direct -> {
                            null
                        }

                        is MirrorPreference.Custom -> {
                            pref.template
                        }

                        is MirrorPreference.Selected -> {
                            state.value.mirrors
                                .firstOrNull { it.id == pref.id }
                                ?.urlTemplate
                        }
                    }
                val targetUrl = MirrorRewriter.probeUrl(template)
                val testResult: TestResult =
                    try {
                        withTimeoutOrNull(TEST_TIMEOUT_MS.milliseconds) {
                            try {
                                val mark = TimeSource.Monotonic.markNow()
                                val response = auxClientProvider.client.get(targetUrl)
                                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                                val status = response.status.value
                                if (status in 200..299) {
                                    TestResult.Success(elapsedMs)
                                } else {
                                    TestResult.HttpError(status)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: UnresolvedAddressException) {
                                TestResult.DnsFailure
                            } catch (e: Exception) {
                                logger.error("MirrorPickerViewModel: mirror test failed for $targetUrl", e)
                                TestResult.Other
                            }
                        } ?: TestResult.Timeout
                    } finally {
                        _state.update { it.copy(isTesting = false) }
                    }

                _state.update { it.copy(testResult = testResult) }
            }
    }

    private fun refresh() {
        if (refreshCatalogJob?.isActive == true) return
        refreshCatalogJob =
            viewModelScope.launch {
                _state.update { it.copy(isRefreshing = true) }
                try {
                    mirrorRepository.refreshCatalog(userInitiated = true)
                } finally {
                    _state.update { it.copy(isRefreshing = false) }
                }
            }
    }

    private fun refreshCatalogInBackground() {
        if (refreshCatalogJob?.isActive == true) return
        refreshCatalogJob =
            viewModelScope.launch {
                mirrorRepository.refreshCatalog(userInitiated = false)
            }
    }

    override fun onCleared() {
        super.onCleared()
        measureJob?.cancel()
        pickFastestJob?.cancel()
        testConnectionJob?.cancel()
        refreshCatalogJob?.cancel()
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 5_000L
    }
}
