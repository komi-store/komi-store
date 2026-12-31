package zed.rainxch.tweaks.presentation.diagnostics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.domain.diagnostics.DiagnosticCapacity
import zed.rainxch.core.domain.diagnostics.DiagnosticExportScope
import zed.rainxch.core.domain.diagnostics.DiagnosticFilter
import zed.rainxch.core.domain.diagnostics.DiagnosticManagement
import zed.rainxch.core.domain.diagnostics.DiagnosticRecord
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.DiagnosticStatus
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.repository.TweaksRepository

data class DiagnosticsState(
    val capacityDraft: String = DiagnosticCapacity.DEFAULT.displayMiB(),
    val capacityError: Boolean = false,
    val visibleLevels: Set<DiagnosticSeverity> = setOf(DiagnosticSeverity.WARN, DiagnosticSeverity.ERROR),
    val records: List<DiagnosticRecord> = emptyList(),
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
    val isLoading: Boolean = false,
    val status: DiagnosticStatus? = null,
    val showClearConfirm: Boolean = false,
    val pendingExport: DiagnosticExportScope? = null,
    val shareError: Boolean = false,
)

@Suppress("TooManyFunctions")
class DiagnosticsViewModel(
    private val management: DiagnosticManagement,
    private val session: DiagnosticSessionController,
    private val shareManager: ShareManager,
    private val tweaksRepository: TweaksRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(DiagnosticsState())
    val state: StateFlow<DiagnosticsState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            management.status.collect { status ->
                _state.update { current ->
                    current.copy(
                        status = status,
                        capacityDraft = if (current.capacityDraft.isBlank()) status.capacity.displayMiB() else current.capacityDraft,
                    )
                }
            }
        }
        viewModelScope.launch {
            tweaksRepository.getDiagnosticVisibleLevels().collect { levels ->
                _state.update { it.copy(visibleLevels = levels) }
                refreshInternal()
            }
        }
        viewModelScope.launch {
            tweaksRepository.getDiagnosticCapacityMiB().collect { mebibytes ->
                val capacity = DiagnosticCapacity.fromMebibytes(mebibytes) ?: DiagnosticCapacity.DEFAULT
                management.setRetentionCapacity(capacity)
                _state.update { it.copy(capacityDraft = capacity.displayMiB()) }
            }
        }
        refresh()
    }

    fun onCapacityChanged(text: String) {
        _state.update { it.copy(capacityDraft = text, capacityError = false) }
    }

    fun onCapacityCommit() {
        val capacity = DiagnosticCapacity.parse(_state.value.capacityDraft)
        if (capacity == null) {
            _state.update { it.copy(capacityError = true) }
            return
        }
        _state.update { it.copy(capacityError = false, capacityDraft = capacity.displayMiB()) }
        viewModelScope.launch {
            management.setRetentionCapacity(capacity)
            tweaksRepository.setDiagnosticCapacityMiB(capacity.mebibytes)
            refreshInternal()
        }
    }

    fun onToggleLevel(level: DiagnosticSeverity) {
        val updated =
            _state.value.visibleLevels.let { selected ->
                if (level in selected) selected - level else selected + level
            }
        _state.update { it.copy(visibleLevels = updated) }
        viewModelScope.launch { tweaksRepository.setDiagnosticVisibleLevels(updated) }
        refresh()
    }

    fun onLoadMore() {
        val current = _state.value
        if (!current.hasMore || current.nextCursor == null || current.isLoading) return
        viewModelScope.launch { loadPage(cursor = current.nextCursor, append = true) }
    }

    fun onRequestClear() {
        _state.update { it.copy(showClearConfirm = true) }
    }

    fun onDismissClear() {
        _state.update { it.copy(showClearConfirm = false) }
    }

    fun onConfirmClear() {
        viewModelScope.launch {
            management.clearHistory()
            session.clearSessionLogs()
            _state.update { it.copy(showClearConfirm = false, records = emptyList(), nextCursor = null, hasMore = false) }
            refreshInternal()
        }
    }

    fun onRequestExport(scope: DiagnosticExportScope) {
        _state.update { it.copy(pendingExport = scope, shareError = false) }
    }

    fun onDismissExport() {
        _state.update { it.copy(pendingExport = null) }
    }

    fun onConfirmExport() {
        val scope = _state.value.pendingExport ?: return
        _state.update { it.copy(pendingExport = null) }
        viewModelScope.launch {
            try {
                val content =
                    when (scope) {
                        DiagnosticExportScope.CURRENT_RESULTS -> management.prepareExport(scope, currentFilter()).content
                        DiagnosticExportScope.ALL_RETAINED -> session.buildShareBundle()
                    }
                if (content.isNullOrBlank()) {
                    _state.update { it.copy(shareError = true) }
                    return@launch
                }
                shareManager.shareFile(
                    fileName = "komi-store-diagnostics.txt",
                    content = content,
                    mimeType = "text/plain",
                )
                _state.update { it.copy(shareError = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(shareError = true) }
            }
        }
    }

    private fun refresh() {
        viewModelScope.launch { refreshInternal() }
    }

    private suspend fun refreshInternal() {
        loadPage(cursor = null, append = false)
    }

    private suspend fun loadPage(
        cursor: String?,
        append: Boolean,
    ) {
        _state.update { it.copy(isLoading = true) }
        try {
            val page = management.query(currentFilter(), cursor = cursor, limit = DiagnosticManagement.DEFAULT_PAGE_SIZE)
            _state.update { current ->
                val records = if (append) current.records + page.records else page.records
                current.copy(
                    records = records.distinctBy { it.level to it.recordOrder },
                    nextCursor = page.nextCursor,
                    hasMore = page.hasMore,
                    isLoading = false,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(isLoading = false) }
        }
    }

    private fun currentFilter(): DiagnosticFilter = DiagnosticFilter(levels = _state.value.visibleLevels)
}
