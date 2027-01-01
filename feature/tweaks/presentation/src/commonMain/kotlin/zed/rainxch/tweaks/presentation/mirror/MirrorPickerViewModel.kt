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
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.mirror.RouteSelector
import zed.rainxch.core.data.network.CustomTemplateValidationError
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.network.NO_MIRROR_REWRITE
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_https
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_validation_invalid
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
    private var lastAutoPoolIds: Set<String>? = null
    private var lastPinnedId: String? = null
    private var lastPinnedOnlyThisMirror: Boolean = false

    init {
        viewModelScope.launch {
            combine(
                mirrorRepository.observeCatalog(),
                mirrorRepository.observePreference(),
                mirrorRepository.observeCustomTemplate(),
                mirrorRepository.observeMeasuredLatencies(),
            ) { catalog, pref, customTemplate, latencies ->
                ObservedMirrorState(
                    catalog = RouteSelector.effectiveCatalog(catalog, customTemplate),
                    pref = pref,
                    customTemplate = customTemplate,
                    latencies = latencies,
                )
            }.collect { observed ->
                when (val pref = observed.pref) {
                    is MirrorPreference.AutoPool -> {
                        lastAutoPoolIds = pref.enabledIds
                    }

                    is MirrorPreference.PinnedSingle -> {
                        lastPinnedId = pref.id
                        lastPinnedOnlyThisMirror = pref.onlyThisMirror
                    }

                    MirrorPreference.DirectOnly -> {}
                }
                _state.update {
                    it.copy(
                        mirrors = observed.catalog,
                        preference = observed.pref,
                        customTemplate = observed.customTemplate,
                        measuredLatencies = observed.latencies,
                        isChoosingPinnedMirror =
                            it.isChoosingPinnedMirror && observed.pref !is MirrorPreference.PinnedSingle,
                    )
                }
            }
        }
        viewModelScope.launch {
            mirrorRepository.observeRemovedNotices().collect { notice ->
                _events.send(MirrorPickerEvent.MirrorRemovedNotice(notice))
            }
        }
        refreshCatalogInBackground()
    }

    @Suppress("CyclomaticComplexMethod")
    fun onAction(action: MirrorPickerAction) {
        when (action) {
            MirrorPickerAction.OnNavigateBack -> {}

            is MirrorPickerAction.OnSelectMode -> {
                selectMode(action.mode)
            }

            is MirrorPickerAction.OnTogglePoolMirror -> {
                togglePoolMirror(action.mirrorId)
            }

            is MirrorPickerAction.OnPinMirror -> {
                pinMirror(action.mirrorId)
            }

            is MirrorPickerAction.OnSetPinnedOnlyThisMirror -> {
                setPinnedOnlyThisMirror(action.onlyThisMirror)
            }

            MirrorPickerAction.OnCustomMirrorClicked -> {
                val existing = state.value.customTemplate
                _state.update {
                    it.copy(
                        isCustomDialogVisible = true,
                        customDraft = existing,
                        customDraftError = validationErrorFor(existing),
                    )
                }
            }

            is MirrorPickerAction.OnCustomDraftChanged -> {
                updateDraft(action.value)
            }

            MirrorPickerAction.OnCustomMirrorConfirm -> {
                confirmCustom()
            }

            MirrorPickerAction.OnCustomMirrorClear -> {
                clearCustom()
            }

            MirrorPickerAction.OnCustomMirrorDismiss -> {
                _state.update { it.copy(isCustomDialogVisible = false) }
            }

            MirrorPickerAction.OnMeasureLatencies -> {
                measureLatencies()
            }

            MirrorPickerAction.OnPickFastest -> {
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

            is MirrorPickerAction.OnRemovedNoticeShown -> {
                viewModelScope.launch { mirrorRepository.markRemovedNoticeShown(action.notice) }
            }
        }
    }

    private fun selectMode(mode: MirrorRoutingMode) {
        val current = state.value
        val nextPref =
            when (mode) {
                MirrorRoutingMode.DIRECT_ONLY -> {
                    MirrorPreference.DirectOnly
                }

                MirrorRoutingMode.AUTO_POOL -> {
                    MirrorPreference.AutoPool(resolveAutoPoolIds(current))
                }

                MirrorRoutingMode.PINNED_SINGLE -> {
                    lastPinnedId
                        ?.let { MirrorPreference.PinnedSingle(it, onlyThisMirror = lastPinnedOnlyThisMirror) }
                        ?.takeIf {
                            RouteSelector.hasValidReleaseAssetRoute(it, current.mirrors, current.customTemplate)
                        }
                }
            }
        _state.update { it.copy(isChoosingPinnedMirror = nextPref == null) }
        if (nextPref == null) return
        viewModelScope.launch {
            mirrorRepository.setPreference(nextPref)
        }
    }

    private fun resolveAutoPoolIds(current: MirrorPickerState): Set<String> {
        val saved =
            lastAutoPoolIds?.takeIf { ids ->
                RouteSelector.hasValidReleaseAssetRoute(
                    MirrorPreference.AutoPool(ids),
                    current.mirrors,
                    current.customTemplate,
                )
            }
        val withOwnMirror =
            RouteSelector.defaultAutoPoolIds(
                catalog = current.mirrors,
                customTemplate = current.customTemplate,
                previousMirrorId = lastPinnedId,
            )
        return when {
            saved == null -> withOwnMirror
            current.preference is MirrorPreference.PinnedSingle -> saved + (withOwnMirror - MirrorConfig.DIRECT_ID)
            else -> saved
        }
    }

    private fun togglePoolMirror(mirrorId: String) {
        val current = state.value
        val pool = current.preference as? MirrorPreference.AutoPool ?: return
        val nextIds =
            if (mirrorId in pool.enabledIds) {
                pool.enabledIds - mirrorId
            } else {
                pool.enabledIds + mirrorId
            }
        if (!RouteSelector.hasValidReleaseAssetRoute(
                MirrorPreference.AutoPool(nextIds),
                current.mirrors,
                current.customTemplate,
            )
        ) {
            viewModelScope.launch {
                _events.send(MirrorPickerEvent.MinimumReleaseRouteRequired)
            }
            return
        }
        viewModelScope.launch {
            mirrorRepository.setPreference(MirrorPreference.AutoPool(nextIds))
        }
    }

    private fun pinMirror(mirrorId: String) {
        val current = state.value
        val onlyThisMirror =
            (current.preference as? MirrorPreference.PinnedSingle)?.onlyThisMirror
                ?: lastPinnedOnlyThisMirror
        val next = MirrorPreference.PinnedSingle(mirrorId, onlyThisMirror = onlyThisMirror)
        if (!RouteSelector.hasValidReleaseAssetRoute(next, current.mirrors, current.customTemplate)) return
        viewModelScope.launch {
            mirrorRepository.setPreference(next)
        }
    }

    private fun setPinnedOnlyThisMirror(onlyThisMirror: Boolean) {
        val current = state.value.preference as? MirrorPreference.PinnedSingle ?: return
        lastPinnedOnlyThisMirror = onlyThisMirror
        viewModelScope.launch {
            mirrorRepository.setPreference(current.copy(onlyThisMirror = onlyThisMirror))
        }
    }

    private fun updateDraft(value: String) {
        _state.update { it.copy(customDraft = value, customDraftError = validationErrorFor(value)) }
    }

    private fun validationErrorFor(value: String): org.jetbrains.compose.resources.StringResource? {
        if (value.isBlank()) return null
        return when (MirrorRewriter.validateCustomTemplate(value)) {
            null -> null
            CustomTemplateValidationError.MUST_USE_HTTPS -> Res.string.mirror_custom_validation_https
            CustomTemplateValidationError.INVALID_TEMPLATE -> Res.string.mirror_custom_validation_invalid
        }
    }

    private fun confirmCustom() {
        val draft = state.value.customDraft.trim()
        if (draft.isBlank() || MirrorRewriter.validateCustomTemplate(draft) != null) return
        val currentPref = state.value.preference
        val isChoosingPinnedMirror = state.value.isChoosingPinnedMirror
        val supportsReleaseAsset = TrafficKind.RELEASE_ASSET in MirrorRewriter.supportedTrafficKinds(draft)
        viewModelScope.launch {
            mirrorRepository.setCustomTemplate(draft)
            when (currentPref) {
                is MirrorPreference.AutoPool -> {
                    if (supportsReleaseAsset && isChoosingPinnedMirror) {
                        mirrorRepository.setPreference(
                            MirrorPreference.PinnedSingle(id = MirrorConfig.CUSTOM_ID, onlyThisMirror = false),
                        )
                    } else if (supportsReleaseAsset && MirrorConfig.CUSTOM_ID !in currentPref.enabledIds) {
                        mirrorRepository.setPreference(
                            MirrorPreference.AutoPool(currentPref.enabledIds + MirrorConfig.CUSTOM_ID),
                        )
                    }
                }

                is MirrorPreference.PinnedSingle -> {
                    if (supportsReleaseAsset && currentPref.id != MirrorConfig.CUSTOM_ID) {
                        mirrorRepository.setPreference(
                            MirrorPreference.PinnedSingle(id = MirrorConfig.CUSTOM_ID, onlyThisMirror = false),
                        )
                    }
                }

                MirrorPreference.DirectOnly -> {
                    if (supportsReleaseAsset) {
                        mirrorRepository.setPreference(
                            MirrorPreference.PinnedSingle(id = MirrorConfig.CUSTOM_ID, onlyThisMirror = false),
                        )
                    }
                }
            }
            _state.update {
                it.copy(
                    isCustomDialogVisible = false,
                    customDraft = "",
                    customDraftError = null,
                )
            }
        }
    }

    private fun clearCustom() {
        viewModelScope.launch {
            mirrorRepository.setCustomTemplate("")
            _state.update {
                it.copy(
                    isCustomDialogVisible = false,
                    customDraft = "",
                    customDraftError = null,
                )
            }
        }
    }

    private fun measureLatencies() {
        if (measureJob?.isActive == true) return
        measureJob =
            viewModelScope.launch {
                _state.update { it.copy(isMeasuringLatencies = true) }
                try {
                    mirrorRepository.measureLatencies(userInitiated = true)
                } finally {
                    _state.update { it.copy(isMeasuringLatencies = false) }
                }
            }
    }

    private fun pickFastest() {
        if (pickFastestJob?.isActive == true) return
        pickFastestJob =
            viewModelScope.launch {
                _state.update { it.copy(isPickingFastest = true, isMeasuringLatencies = true) }
                try {
                    val measured = mirrorRepository.measureLatencies(userInitiated = true).getOrNull().orEmpty()
                    val fastest =
                        state.value.mirrors
                            .filter { TrafficKind.RELEASE_ASSET in it.trafficKinds }
                            .mapNotNull { mirror -> measured[mirror.id]?.let { latency -> mirror to latency } }
                            .filter { (_, latency) -> latency >= 0 }
                            .minByOrNull { (_, latency) -> latency }
                    if (fastest == null) {
                        _events.send(MirrorPickerEvent.NoMirrorResponded)
                    } else {
                        val (mirror, latencyMs) = fastest
                        mirrorRepository.setPreference(
                            MirrorPreference.PinnedSingle(id = mirror.id, onlyThisMirror = false),
                        )
                        _events.send(MirrorPickerEvent.FastestMirrorChosen(mirror, latencyMs))
                    }
                } finally {
                    _state.update { it.copy(isPickingFastest = false, isMeasuringLatencies = false) }
                }
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runTest() {
        testConnectionJob?.cancel()
        testConnectionJob =
            viewModelScope.launch {
                _state.update { it.copy(isTesting = true, testResult = null) }
                val current = state.value
                val snapshot =
                    RoutePlanSnapshot(
                        preference = current.preference,
                        catalog = current.mirrors,
                        customTemplate = current.customTemplate,
                        measuredLatencies = current.measuredLatencies,
                    )
                val primaryRoute = RouteSelector.compileAllowedRoutes(snapshot, TrafficKind.RAW_FILE).firstOrNull()
                val targetUrl = MirrorRewriter.probeUrl(primaryRoute?.urlTemplate)
                val testResult: TestResult =
                    try {
                        withTimeoutOrNull(TEST_TIMEOUT_MS.milliseconds) {
                            try {
                                val mark = TimeSource.Monotonic.markNow()
                                val response =
                                    auxClientProvider.client.get(targetUrl) {
                                        attributes.put(NO_MIRROR_REWRITE, true)
                                    }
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
            viewModelScope.launch(UserRetry) {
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

    private data class ObservedMirrorState(
        val catalog: List<MirrorConfig>,
        val pref: MirrorPreference,
        val customTemplate: String,
        val latencies: Map<String, Int>,
    )

    private companion object {
        const val TEST_TIMEOUT_MS = 5_000L
    }
}
