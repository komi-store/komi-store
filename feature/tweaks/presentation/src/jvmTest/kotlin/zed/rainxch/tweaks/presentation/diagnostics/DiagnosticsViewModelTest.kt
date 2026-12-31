package zed.rainxch.tweaks.presentation.diagnostics

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.diagnostics.DiagnosticCapacity
import zed.rainxch.core.domain.diagnostics.DiagnosticExport
import zed.rainxch.core.domain.diagnostics.DiagnosticExportScope
import zed.rainxch.core.domain.diagnostics.DiagnosticFilter
import zed.rainxch.core.domain.diagnostics.DiagnosticLevelStatus
import zed.rainxch.core.domain.diagnostics.DiagnosticManagement
import zed.rainxch.core.domain.diagnostics.DiagnosticPage
import zed.rainxch.core.domain.diagnostics.DiagnosticRecord
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.DiagnosticStatus
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.repository.TweaksRepository
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiagnosticsViewModelTest {
    @Test
    fun persisted_view_filter_and_capacity_are_loaded_and_saved() =
        runBlocking {
            val visible = setOf(DiagnosticSeverity.WARN, DiagnosticSeverity.ERROR)
            val management = FakeManagement()
            val repo = FakeTweaksRepository(visible, 8L)
            val viewModel = DiagnosticsViewModel(management, FakeSession(), NoopShareManager, repo.api)

            await { management.capacity.mebibytes == 8L && viewModel.state.value.capacityDraft == "8" }
            assertEquals(visible, viewModel.state.value.visibleLevels)

            viewModel.onToggleLevel(DiagnosticSeverity.DEBUG)
            await { DiagnosticSeverity.DEBUG in viewModel.state.value.visibleLevels }
            await { repo.savedVisible == visible + DiagnosticSeverity.DEBUG }

            viewModel.onCapacityChanged(" 12 ")
            viewModel.onCapacityCommit()
            await { repo.savedCapacity == 12L && management.capacity.mebibytes == 12L }
            assertEquals("12", viewModel.state.value.capacityDraft)
            assertFalse(viewModel.state.value.capacityError)
        }

    @Test
    fun invalid_capacity_is_rejected_without_changing_retention() =
        runBlocking {
            val management = FakeManagement()
            val repo = FakeTweaksRepository(setOf(DiagnosticSeverity.WARN, DiagnosticSeverity.ERROR), 4L)
            val viewModel = DiagnosticsViewModel(management, FakeSession(), NoopShareManager, repo.api)

            await { management.capacity.mebibytes == 4L }
            viewModel.onCapacityChanged("3")
            viewModel.onCapacityCommit()
            delay(50)

            assertTrue(viewModel.state.value.capacityError)
            assertEquals(4L, management.capacity.mebibytes)
            assertEquals(null, repo.savedCapacity)
        }

    @Test
    fun export_uses_the_current_view_filter_and_clear_confirms_then_refreshes() =
        runBlocking {
            val management = FakeManagement()
            val share = RecordingShareManager()
            val repo = FakeTweaksRepository(setOf(DiagnosticSeverity.WARN), 4L)
            val session = FakeSession()
            val viewModel = DiagnosticsViewModel(management, session, share, repo.api)
            await { management.queries.get() > 0 }

            viewModel.onRequestExport(DiagnosticExportScope.CURRENT_RESULTS)
            viewModel.onConfirmExport()
            await { share.sharedContent != null }
            assertEquals(setOf(DiagnosticSeverity.WARN), management.lastExportFilter?.levels)
            assertEquals(DiagnosticExportScope.CURRENT_RESULTS, management.lastExportScope)
            assertFalse(viewModel.state.value.shareError)

            viewModel.onRequestClear()
            assertTrue(viewModel.state.value.showClearConfirm)
            val queriesBeforeClear = management.queries.get()
            viewModel.onConfirmClear()
            await { management.clears.get() == 1 && management.queries.get() > queriesBeforeClear }
            assertFalse(viewModel.state.value.showClearConfirm)
            assertEquals(emptyList(), viewModel.state.value.records)
            assertEquals(1, session.clears.get())
        }

    @Test
    fun nothing_is_shared_before_the_warning_is_confirmed() =
        runBlocking {
            val share = RecordingShareManager()
            val repo = FakeTweaksRepository(setOf(DiagnosticSeverity.WARN), 4L)
            val viewModel = DiagnosticsViewModel(FakeManagement(), FakeSession(), share, repo.api)

            viewModel.onRequestExport(DiagnosticExportScope.ALL_RETAINED)
            assertEquals(DiagnosticExportScope.ALL_RETAINED, viewModel.state.value.pendingExport)
            viewModel.onDismissExport()
            viewModel.onConfirmExport()
            delay(50)
            assertNull(share.sharedContent)

            viewModel.onRequestExport(DiagnosticExportScope.ALL_RETAINED)
            viewModel.onConfirmExport()
            await { share.sharedContent != null }
            assertEquals("records, app log and crash report", share.sharedContent)
            assertNull(viewModel.state.value.pendingExport)
        }

    @Test
    fun loading_more_never_shows_a_record_twice() =
        runBlocking {
            val management = FakeManagement()
            management.page = { cursor ->
                if (cursor == null) {
                    DiagnosticPage(listOf(record(3L), record(2L)), nextCursor = "2", hasMore = true)
                } else {
                    DiagnosticPage(listOf(record(2L), record(1L)), nextCursor = null, hasMore = false)
                }
            }
            val repo = FakeTweaksRepository(setOf(DiagnosticSeverity.WARN), 4L)
            val viewModel = DiagnosticsViewModel(management, FakeSession(), NoopShareManager, repo.api)
            await { management.queries.get() >= 2 && viewModel.state.value.hasMore }
            delay(50)

            viewModel.onLoadMore()

            await { !viewModel.state.value.hasMore }
            assertEquals(
                listOf(3L, 2L, 1L),
                viewModel.state.value.records
                    .map { it.recordOrder },
            )
        }

    private fun record(order: Long): DiagnosticRecord =
        DiagnosticRecord(
            level = DiagnosticSeverity.WARN,
            recordOrder = order,
            line = "{}",
            timestamp = null,
            eventName = null,
            operationId = null,
        )

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(3_000) {
            while (!condition()) delay(5)
        }
    }

    private class FakeSession : DiagnosticSessionController {
        val clears = AtomicInteger()

        override suspend fun buildShareBundle(): String = "records, app log and crash report"

        override suspend fun clearSessionLogs() {
            clears.incrementAndGet()
        }
    }

    private class FakeManagement : DiagnosticManagement {
        private val _status =
            MutableStateFlow(
                DiagnosticStatus(
                    capacity = DiagnosticCapacity.DEFAULT,
                    usedBytes = 0L,
                    levels =
                        DiagnosticSeverity.entries.associateWith {
                            DiagnosticLevelStatus(droppedEvents = 0L, writeFailures = 0L)
                        },
                    historyGeneration = 0L,
                ),
            )
        override val status: StateFlow<DiagnosticStatus> = _status.asStateFlow()

        @Volatile var capacity: DiagnosticCapacity = DiagnosticCapacity.DEFAULT
        val queries = AtomicInteger()
        val clears = AtomicInteger()

        @Volatile var page: (String?) -> DiagnosticPage = { DiagnosticPage(emptyList(), nextCursor = null, hasMore = false) }

        @Volatile var lastExportScope: DiagnosticExportScope? = null

        @Volatile var lastExportFilter: DiagnosticFilter? = null

        override suspend fun query(
            filter: DiagnosticFilter,
            cursor: String?,
            limit: Int,
        ): DiagnosticPage {
            queries.incrementAndGet()
            return page(cursor)
        }

        override suspend fun setRetentionCapacity(capacity: DiagnosticCapacity): Boolean {
            this.capacity = capacity
            _status.value = _status.value.copy(capacity = capacity)
            return true
        }

        override suspend fun clearHistory(): Boolean {
            clears.incrementAndGet()
            return true
        }

        override suspend fun prepareExport(
            scope: DiagnosticExportScope,
            filter: DiagnosticFilter,
        ): DiagnosticExport {
            lastExportScope = scope
            lastExportFilter = filter
            return DiagnosticExport(
                content = "{\"severity\":\"WARN\"}",
                scope = scope,
                levelCounts = emptyMap(),
                capacity = capacity,
            )
        }
    }

    private class FakeTweaksRepository(
        visible: Set<DiagnosticSeverity>,
        capacity: Long,
    ) {
        private val visibleFlow = MutableStateFlow(visible)
        private val capacityFlow = MutableStateFlow(capacity)

        @Volatile var savedVisible: Set<DiagnosticSeverity>? = null

        @Volatile var savedCapacity: Long? = null

        @Suppress("UNCHECKED_CAST")
        val api: TweaksRepository =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getDiagnosticVisibleLevels" -> {
                        visibleFlow
                    }

                    "getDiagnosticCapacityMiB" -> {
                        capacityFlow
                    }

                    "setDiagnosticVisibleLevels" -> {
                        savedVisible = args[0] as Set<DiagnosticSeverity>
                        visibleFlow.value = savedVisible!!
                        Unit
                    }

                    "setDiagnosticCapacityMiB" -> {
                        savedCapacity = args[0] as Long
                        capacityFlow.value = savedCapacity!!
                        Unit
                    }

                    "toString" -> {
                        "FakeTweaksRepository"
                    }

                    "hashCode" -> {
                        System.identityHashCode(this)
                    }

                    "equals" -> {
                        this === args[0]
                    }

                    else -> {
                        error("Unexpected TweaksRepository call: ${method.name}")
                    }
                }
            } as TweaksRepository
    }

    private object NoopShareManager : ShareManager {
        override val canPickDirectory: Boolean = false

        override fun shareText(text: String) = Unit

        override fun shareFile(
            fileName: String,
            content: String,
            mimeType: String,
        ) = Unit

        override fun pickFile(
            mimeType: String,
            onResult: (String?) -> Unit,
        ) = Unit

        override fun pickDirectory(
            title: String,
            onResult: (String?) -> Unit,
        ) = onResult(null)
    }

    private class RecordingShareManager : ShareManager {
        override val canPickDirectory: Boolean = false

        @Volatile var sharedContent: String? = null

        override fun shareText(text: String) = Unit

        override fun shareFile(
            fileName: String,
            content: String,
            mimeType: String,
        ) {
            sharedContent = content
        }

        override fun pickFile(
            mimeType: String,
            onResult: (String?) -> Unit,
        ) = Unit

        override fun pickDirectory(
            title: String,
            onResult: (String?) -> Unit,
        ) = onResult(null)
    }
}
