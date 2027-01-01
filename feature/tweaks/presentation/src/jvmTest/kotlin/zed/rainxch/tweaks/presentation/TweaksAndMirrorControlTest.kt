package zed.rainxch.tweaks.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorRemoved
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.ProxyTestOutcome
import zed.rainxch.core.domain.network.ProxyTester
import zed.rainxch.core.domain.network.TranslationModelCatalog
import zed.rainxch.core.domain.repository.CacheRepository
import zed.rainxch.core.domain.repository.ExternalInstallerRepository
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskHandle
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.AggressiveOemDetector
import zed.rainxch.core.domain.system.AppVersionInfo
import zed.rainxch.core.domain.system.InstallerStatusProvider
import zed.rainxch.core.domain.system.UpdateScheduleManager
import zed.rainxch.tweaks.presentation.components.desktop.DesktopSection
import zed.rainxch.tweaks.presentation.mirror.MirrorPickerAction
import zed.rainxch.tweaks.presentation.mirror.MirrorPickerEvent
import zed.rainxch.tweaks.presentation.mirror.MirrorPickerViewModel
import zed.rainxch.tweaks.presentation.mirror.MirrorRoutingMode
import zed.rainxch.tweaks.presentation.utils.TweaksDeepLinkBus
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TweaksAndMirrorControlTest {
    @Test
    @Suppress("LongMethod")
    fun test_g_mirror_picker_pick_fastest_is_single_flight_and_cancels_on_clear() {
        runBlocking {
            val measureCalls = AtomicInteger(0)
            val firstMeasureStarted = CompletableDeferred<Unit>()
            val releaseMeasure = CompletableDeferred<Unit>()
            val testConnStarted = CompletableDeferred<Unit>()
            val testConnCancelled = CompletableDeferred<Boolean>()

            val fakeMirrorRepo =
                FakeMirrorRepository(
                    onMeasure = {
                        val call = measureCalls.incrementAndGet()
                        if (call == 1) {
                            firstMeasureStarted.complete(Unit)
                            releaseMeasure.await()
                        }
                        Result.success(mapOf("direct" to 40, "m1" to 20))
                    },
                )
            val mockClient =
                HttpClient(
                    MockEngine {
                        testConnStarted.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            testConnCancelled.complete(true)
                            throw e
                        }
                        respond("ok", HttpStatusCode.OK)
                    },
                )
            try {
                val vm =
                    MirrorPickerViewModel(
                        mirrorRepository = fakeMirrorRepo,
                        auxClientProvider = DiscoveryAuxClientProvider.fixed(mockClient),
                        logger = NoOpLogger,
                    )
                val store = attachToStore(vm)

                // Init must NOT auto-probe any mirror (DirectOnly zero-byte guarantee).
                delay(50L)
                assertEquals(0, measureCalls.get(), "Opening MirrorPicker must not auto-probe mirrors")

                // Manual OnMeasureLatencies must be single-flight while running.
                vm.onAction(MirrorPickerAction.OnMeasureLatencies)
                withTimeout(5_000L) { firstMeasureStarted.await() }
                vm.onAction(MirrorPickerAction.OnMeasureLatencies)
                vm.onAction(MirrorPickerAction.OnMeasureLatencies)
                delay(30L)
                assertEquals(1, measureCalls.get(), "Manual measureLatencies must be single-flight")

                releaseMeasure.complete(Unit)
                withTimeout(5_000L) {
                    while (vm.state.value.isMeasuringLatencies) delay(10L)
                }

                // Start connection test then clear the ViewModel -> test request must cancel immediately.
                vm.onAction(MirrorPickerAction.OnTestConnection)
                withTimeout(5_000L) { testConnStarted.await() }
                store.clear()
                assertTrue(withTimeout(5_000L) { testConnCancelled.await() })
            } finally {
                mockClient.close()
            }
        }
    }

    @Test
    fun mirror_picker_keeps_a_removed_mirror_notice_until_it_was_shown() {
        val repository = FakeMirrorRepository(onMeasure = { Result.success(emptyMap()) })
        withMirrorPicker(repository) { vm ->
            val notice = MirrorRemoved(displayName = "ghfast.top")
            repository.removed.emit(notice)

            val event = withTimeout(5_000L) { vm.events.first() }
            assertEquals(MirrorPickerEvent.MirrorRemovedNotice(notice), event)
            assertTrue(repository.shownNotices.isEmpty(), "sending the event is not showing it yet")

            vm.onAction(MirrorPickerAction.OnRemovedNoticeShown(notice))
            withTimeout(5_000L) { while (repository.shownNotices.isEmpty()) delay(10L) }
            assertEquals(listOf(notice), repository.shownNotices.toList())
        }
    }

    @Test
    fun pinned_waits_for_a_choice_instead_of_picking_a_mirror() {
        val repository = FakeMirrorRepository(onMeasure = { Result.success(emptyMap()) })
        withMirrorPicker(repository) { vm ->
            vm.onAction(MirrorPickerAction.OnSelectMode(MirrorRoutingMode.PINNED_SINGLE))

            assertEquals(MirrorRoutingMode.PINNED_SINGLE, vm.state.value.routingMode)
            assertTrue(vm.state.value.isChoosingPinnedMirror)
            delay(50L)
            assertEquals(MirrorPreference.DirectOnly, repository.observePreference().first())

            vm.onAction(MirrorPickerAction.OnPinMirror("m1"))
            withTimeout(5_000L) { while (vm.state.value.isChoosingPinnedMirror) delay(10L) }
            assertEquals(MirrorPreference.PinnedSingle("m1"), repository.observePreference().first())
        }
    }

    @Test
    fun leaving_pinned_before_a_choice_keeps_the_saved_mode() {
        val repository = FakeMirrorRepository(onMeasure = { Result.success(emptyMap()) })
        withMirrorPicker(repository) { vm ->
            vm.onAction(MirrorPickerAction.OnSelectMode(MirrorRoutingMode.PINNED_SINGLE))
            vm.onAction(MirrorPickerAction.OnSelectMode(MirrorRoutingMode.DIRECT_ONLY))

            assertEquals(MirrorRoutingMode.DIRECT_ONLY, vm.state.value.routingMode)
            assertFalse(vm.state.value.isChoosingPinnedMirror)
        }
    }

    @Test
    fun switching_from_pinned_to_the_auto_pool_keeps_the_own_mirror() {
        val repository = FakeMirrorRepository(onMeasure = { Result.success(emptyMap()) })
        withMirrorPicker(repository) { vm ->
            // The first switch has no saved pool, the second one has a pool without the mirror.
            repeat(2) {
                repository.setPreference(MirrorPreference.PinnedSingle("m1"))
                withTimeout(5_000L) {
                    while (vm.state.value.routingMode != MirrorRoutingMode.PINNED_SINGLE) delay(10L)
                }

                vm.onAction(MirrorPickerAction.OnSelectMode(MirrorRoutingMode.AUTO_POOL))
                withTimeout(5_000L) {
                    while (vm.state.value.routingMode != MirrorRoutingMode.AUTO_POOL) delay(10L)
                }
                assertEquals(
                    MirrorPreference.AutoPool(setOf("m1", MirrorConfig.DIRECT_ID)),
                    repository.observePreference().first(),
                )

                repository.setPreference(MirrorPreference.AutoPool(setOf(MirrorConfig.DIRECT_ID)))
                withTimeout(5_000L) {
                    while (vm.state.value.preference != MirrorPreference.AutoPool(setOf(MirrorConfig.DIRECT_ID))) {
                        delay(10L)
                    }
                }
            }
        }
    }

    @Test
    fun pick_fastest_says_which_mirror_it_chose() {
        val repository = FakeMirrorRepository(onMeasure = { Result.success(mapOf("direct" to 300, "m1" to 80)) })
        withMirrorPicker(repository) { vm ->
            vm.onAction(MirrorPickerAction.OnPickFastest)

            val event = withTimeout(5_000L) { vm.events.first() }
            val chosen = assertIs<MirrorPickerEvent.FastestMirrorChosen>(event)
            assertEquals("m1", chosen.mirror.id)
            assertEquals(80, chosen.latencyMs)
            assertEquals(MirrorPreference.PinnedSingle("m1"), repository.observePreference().first())
        }
    }

    @Test
    fun pick_fastest_says_when_no_mirror_answers_and_changes_nothing() {
        val results =
            ArrayDeque<Result<Map<String, Int>>>(
                listOf(Result.success(mapOf("m1" to 80)), Result.success(emptyMap())),
            )
        val repository = FakeMirrorRepository(onMeasure = { results.removeFirst() })
        withMirrorPicker(repository) { vm ->
            vm.onAction(MirrorPickerAction.OnMeasureLatencies)
            withTimeout(5_000L) {
                while (vm.state.value.measuredLatencies
                        .isEmpty() || vm.state.value.isMeasuringLatencies
                ) {
                    delay(10L)
                }
            }
            vm.onAction(MirrorPickerAction.OnPickFastest)

            assertEquals(MirrorPickerEvent.NoMirrorResponded, withTimeout(5_000L) { vm.events.first() })
            assertEquals(MirrorPreference.DirectOnly, repository.observePreference().first())
        }
    }

    private fun withMirrorPicker(
        repository: FakeMirrorRepository,
        block: suspend (MirrorPickerViewModel) -> Unit,
    ) {
        runBlocking {
            val client = HttpClient(MockEngine { respond("ok", HttpStatusCode.OK) })
            val vm =
                MirrorPickerViewModel(
                    mirrorRepository = repository,
                    auxClientProvider = DiscoveryAuxClientProvider.fixed(client),
                    logger = NoOpLogger,
                )
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) {
                    while (vm.state.value.mirrors
                            .isEmpty()
                    ) {
                        delay(10L)
                    }
                }
                block(vm)
            } finally {
                store.clear()
                client.close()
            }
        }
    }

    @Test
    fun test_g_tweaks_vm_cancels_proxy_tests_on_collapse_switch_dismiss_clear_and_wires_soft_reset() {
        runBlocking {
            val probeHarness = HangingProxyTesterHarness()
            val fakeUpdateTasks = RecordingUpdateTasks()
            val vm = createTweaksViewModel(probeHarness.tester, fakeUpdateTasks)
            val store = attachToStore(vm)
            val stateCollector = launch { vm.state.collect {} }
            try {
                vm.onAction(TweaksAction.OnConnectionMasterExpandToggle)
                vm.onAction(TweaksAction.OnMasterProxyTest)
                probeHarness.awaitActiveCount(3)
                withTimeout(5_000L) { while (!vm.state.value.masterProxyForm.isTestInProgress) delay(10L) }
                vm.onAction(TweaksAction.OnConnectionMasterExpandToggle)
                probeHarness.awaitIdle()
                withTimeout(5_000L) { while (vm.state.value.masterProxyForm.isTestInProgress) delay(10L) }
                assertFalse(vm.state.value.masterProxyForm.isTestInProgress)
                assertTrue(probeHarness.cancelledTests.get() >= 3)

                assertScopeTestCancelled(vm, probeHarness, ProxyScope.DISCOVERY) {
                    vm.onAction(TweaksAction.OnProxyScopeExpandToggle(ProxyScope.DOWNLOAD))
                }
                assertScopeTestCancelled(vm, probeHarness, ProxyScope.DOWNLOAD) {
                    vm.onAction(TweaksAction.OnDesktopSectionSelected(DesktopSection.PRIVACY))
                }
                assertScopeTestCancelled(vm, probeHarness, ProxyScope.TRANSLATION) {
                    vm.onAction(TweaksAction.OnConnectionPasteSheetDismiss)
                }

                vm.onAction(TweaksAction.OnResetNetworkSoftState)
                withTimeout(5_000L) { while (fakeUpdateTasks.resetCalls.get() < 1) delay(10L) }
                assertEquals(1, fakeUpdateTasks.resetCalls.get())

                // Active proxy test cancelled cleanly when ViewModelStore clears the ViewModel.
                val cancelledBeforeClear = probeHarness.cancelledTests.get()
                probeHarness.resetEntered()
                vm.onAction(TweaksAction.OnProxyTest(ProxyScope.DISCOVERY))
                probeHarness.awaitEntered()
                store.clear()
                probeHarness.awaitIdle()
                assertTrue(probeHarness.cancelledTests.get() > cancelledBeforeClear)
            } finally {
                stateCollector.cancel()
                store.clear()
            }
        }
    }

    @Test
    fun tweaks_vm_loads_clamps_and_persists_max_concurrent_requests() {
        runBlocking {
            val maxThreadsFlow = MutableStateFlow(16)
            val persisted = CopyOnWriteArrayList<Int>()
            val vm = createTweaksViewModelWithRepo(fakeMaxThreadsRepo(maxThreadsFlow, persisted))
            val store = attachToStore(vm)
            val collector = launch { vm.state.collect {} }
            try {
                withTimeout(2_000L) { while (vm.state.value.maxConcurrentRequests != 16) delay(10L) }

                vm.onAction(TweaksAction.OnMaxConcurrentRequestsChanged(0))
                awaitPersistedThreads(vm, persisted, expectedCount = 1, expectedValue = 2)

                vm.onAction(TweaksAction.OnMaxConcurrentRequestsChanged(64))
                awaitPersistedThreads(vm, persisted, expectedCount = 2, expectedValue = 32)

                vm.onAction(TweaksAction.OnMaxConcurrentRequestsChanged(20))
                awaitPersistedThreads(vm, persisted, expectedCount = 3, expectedValue = 20)
            } finally {
                collector.cancel()
                store.clear()
            }
        }
    }

    @Test
    fun tweaks_vm_handles_connectivity_deep_link_by_selecting_section_and_emitting_scroll() {
        runBlocking {
            TweaksDeepLinkBus.consumeConnectivity()
            val vm = createTweaksViewModel(HangingProxyTesterHarness().tester, RecordingUpdateTasks())
            val store = attachToStore(vm)
            val receivedEvents = CopyOnWriteArrayList<TweaksEvent>()
            val stateJob = launch { vm.state.collect {} }
            val eventJob = launch { vm.events.collect { receivedEvents += it } }
            try {
                vm.onAction(TweaksAction.OnDesktopSectionSelected(DesktopSection.PRIVACY))
                withTimeout(2_000L) {
                    while (vm.state.value.desktopSection != DesktopSection.PRIVACY) delay(10L)
                }

                TweaksDeepLinkBus.requestConnectivitySection()

                withTimeout(2_000L) {
                    while (
                        vm.state.value.desktopSection != DesktopSection.CONNECTIVITY ||
                        TweaksEvent.OnScrollToConnectivity !in receivedEvents
                    ) {
                        delay(10L)
                    }
                }
                assertEquals(DesktopSection.CONNECTIVITY, vm.state.value.desktopSection)
                assertTrue(TweaksEvent.OnScrollToConnectivity in receivedEvents)
            } finally {
                TweaksDeepLinkBus.consumeConnectivity()
                eventJob.cancel()
                stateJob.cancel()
                store.clear()
            }
        }
    }

    private suspend fun awaitPersistedThreads(
        vm: TweaksViewModel,
        persisted: CopyOnWriteArrayList<Int>,
        expectedCount: Int,
        expectedValue: Int,
    ) {
        withTimeout(2_000L) {
            while (persisted.size < expectedCount || vm.state.value.maxConcurrentRequests != expectedValue) {
                delay(10L)
            }
        }
        assertEquals(expectedValue, vm.state.value.maxConcurrentRequests)
        assertEquals(expectedValue, persisted.last())
    }

    private fun fakeMaxThreadsRepo(
        maxThreadsFlow: MutableStateFlow<Int>,
        persisted: CopyOnWriteArrayList<Int>,
    ): TweaksRepository =
        Proxy.newProxyInstance(
            TweaksRepository::class.java.classLoader,
            arrayOf(TweaksRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getMaxConcurrentRequests" -> {
                    maxThreadsFlow
                }

                "setMaxConcurrentRequests" -> {
                    val count = args[0] as Int
                    persisted += count
                    maxThreadsFlow.value = count
                    Unit
                }

                "toString" -> {
                    "FakeTweaksRepository"
                }

                "hashCode" -> {
                    0
                }

                "equals" -> {
                    false
                }

                else -> {
                    if (Flow::class.java.isAssignableFrom(method.returnType)) emptyFlow<Any?>() else null
                }
            }
        } as TweaksRepository

    private fun createTweaksViewModelWithRepo(tweaksRepository: TweaksRepository): TweaksViewModel =
        TweaksViewModel(
            tweaksRepository = tweaksRepository,
            translationModelCatalog = lenientStub(TranslationModelCatalog::class.java),
            externalInstallerRepository = lenientStub(ExternalInstallerRepository::class.java),
            appVersionInfo = lenientStub(AppVersionInfo::class.java),
            installerStatusProvider = lenientStub(InstallerStatusProvider::class.java),
            proxyRepository = lenientStub(ProxyRepository::class.java),
            proxyTester = HangingProxyTesterHarness().tester,
            localNetworkAccessGate = lenientStub(LocalNetworkAccessGate::class.java),
            updateScheduleManager = lenientStub(UpdateScheduleManager::class.java),
            seenReposRepository = lenientStub(SeenReposRepository::class.java),
            logger = NoOpLogger,
            aggressiveOemDetector = lenientStub(AggressiveOemDetector::class.java),
            cacheRepository = lenientStub(CacheRepository::class.java),
            diagnosticSession = lenientStub(DiagnosticSessionController::class.java),
            shareManager = lenientStub(ShareManager::class.java),
            updateTasks = RecordingUpdateTasks(),
        )

    private suspend fun assertScopeTestCancelled(
        vm: TweaksViewModel,
        harness: HangingProxyTesterHarness,
        scope: ProxyScope,
        cancelTrigger: () -> Unit,
    ) {
        if (vm.state.value.expandedProxyScope != scope) {
            vm.onAction(TweaksAction.OnProxyScopeExpandToggle(scope))
        }
        harness.resetEntered()
        vm.onAction(TweaksAction.OnProxyTest(scope))
        harness.awaitEntered()
        withTimeout(5_000L) {
            while (!vm.state.value
                    .formFor(scope)
                    .isTestInProgress
            ) {
                delay(10L)
            }
        }
        cancelTrigger()
        harness.awaitIdle()
        withTimeout(5_000L) {
            while (vm.state.value
                    .formFor(scope)
                    .isTestInProgress
            ) {
                delay(10L)
            }
        }
        assertFalse(
            vm.state.value
                .formFor(scope)
                .isTestInProgress,
        )
    }

    private fun <VM : ViewModel> attachToStore(vm: VM): ViewModelStore {
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        ViewModelProvider.create(store, factory)[vm::class]
        return store
    }

    private fun createTweaksViewModel(
        proxyTester: ProxyTester,
        updateTasks: UpdateTasks,
    ): TweaksViewModel =
        TweaksViewModel(
            tweaksRepository = lenientStub(TweaksRepository::class.java),
            translationModelCatalog = lenientStub(TranslationModelCatalog::class.java),
            externalInstallerRepository = lenientStub(ExternalInstallerRepository::class.java),
            appVersionInfo = lenientStub(AppVersionInfo::class.java),
            installerStatusProvider = lenientStub(InstallerStatusProvider::class.java),
            proxyRepository = lenientStub(ProxyRepository::class.java),
            proxyTester = proxyTester,
            localNetworkAccessGate = lenientStub(LocalNetworkAccessGate::class.java),
            updateScheduleManager = lenientStub(UpdateScheduleManager::class.java),
            seenReposRepository = lenientStub(SeenReposRepository::class.java),
            logger = NoOpLogger,
            aggressiveOemDetector = lenientStub(AggressiveOemDetector::class.java),
            cacheRepository = lenientStub(CacheRepository::class.java),
            diagnosticSession = lenientStub(DiagnosticSessionController::class.java),
            shareManager = lenientStub(ShareManager::class.java),
            updateTasks = updateTasks,
        )

    private class HangingProxyTesterHarness {
        val activeTests = AtomicInteger(0)
        val cancelledTests = AtomicInteger(0)
        private var entered = CompletableDeferred<Unit>()

        val tester: ProxyTester =
            object : ProxyTester {
                override suspend fun test(config: ProxyConfig): ProxyTestOutcome {
                    activeTests.incrementAndGet()
                    entered.complete(Unit)
                    try {
                        delay(60_000L)
                        return ProxyTestOutcome.Success(10L)
                    } catch (e: CancellationException) {
                        cancelledTests.incrementAndGet()
                        throw e
                    } finally {
                        activeTests.decrementAndGet()
                    }
                }
            }

        fun resetEntered() {
            entered = CompletableDeferred()
        }

        suspend fun awaitEntered() = withTimeout(5_000L) { entered.await() }

        suspend fun awaitActiveCount(target: Int) =
            withTimeout(5_000L) {
                while (activeTests.get() < target) delay(10L)
            }

        suspend fun awaitIdle() =
            withTimeout(5_000L) {
                while (activeTests.get() != 0) delay(10L)
            }
    }

    private class RecordingUpdateTasks : UpdateTasks {
        val resetCalls = AtomicInteger(0)

        override suspend fun checkWindow(
            packageName: String,
            demand: TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateCheckResult> = error("unused")

        override suspend fun checkAll(
            demand: TaskDemand,
            userInitiated: Boolean,
        ): TaskHandle<UpdateSummary> = error("unused")

        override suspend fun cancelWindow(packageName: String) = Unit

        override suspend fun cancelAll() = Unit

        override suspend fun resetSoftState() {
            resetCalls.incrementAndGet()
        }
    }

    private class FakeMirrorRepository(
        private val onMeasure: suspend () -> Result<Map<String, Int>>,
    ) : MirrorRepository {
        private val catalog =
            MutableStateFlow(
                listOf(
                    MirrorConfig(
                        id = "direct",
                        name = "Direct",
                        urlTemplate = null,
                        type = MirrorType.OFFICIAL,
                        status = MirrorStatus.OK,
                        latencyMs = null,
                        lastCheckedAt = null,
                    ),
                    MirrorConfig(
                        id = "m1",
                        name = "Mirror 1",
                        urlTemplate = "https://mirror1.test/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.OK,
                        latencyMs = null,
                        lastCheckedAt = null,
                    ),
                ),
            )
        private val pref = MutableStateFlow<MirrorPreference>(MirrorPreference.DirectOnly)
        private val customTemplate = MutableStateFlow("")
        private val latencies = MutableStateFlow<Map<String, Int>>(emptyMap())
        val removed = MutableSharedFlow<MirrorRemoved>(replay = 1)
        val shownNotices = CopyOnWriteArrayList<MirrorRemoved>()

        override fun observeCatalog(): Flow<List<MirrorConfig>> = catalog

        override suspend fun refreshCatalog(): Result<Unit> = Result.success(Unit)

        override fun observePreference(): Flow<MirrorPreference> = pref

        override suspend fun setPreference(pref: MirrorPreference) {
            this.pref.value = pref
        }

        override fun observeCustomTemplate(): Flow<String> = customTemplate

        override suspend fun setCustomTemplate(template: String) {
            customTemplate.value = template
        }

        override fun observeMeasuredLatencies(): Flow<Map<String, Int>> = latencies

        override suspend fun measureLatencies(): Result<Map<String, Int>> {
            val res = onMeasure()
            res.onSuccess { latencies.value = it }
            return res
        }

        override fun observeRemovedNotices(): Flow<MirrorRemoved> = removed

        override suspend fun markRemovedNoticeShown(notice: MirrorRemoved) {
            shownNotices += notice
        }
    }

    private object NoOpLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }

    @Suppress("CyclomaticComplexMethod")
    private fun <T : Any> lenientStub(interfaceType: Class<T>): T =
        requireNotNull(
            interfaceType.cast(
                Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                    when {
                        method.name == "toString" -> {
                            "stub ${interfaceType.simpleName}"
                        }

                        method.name == "hashCode" -> {
                            System.identityHashCode(proxy)
                        }

                        method.name == "equals" -> {
                            proxy === args?.firstOrNull()
                        }

                        StateFlow::class.java.isAssignableFrom(method.returnType) -> {
                            MutableStateFlow<Any?>(null)
                        }

                        Flow::class.java.isAssignableFrom(method.returnType) -> {
                            emptyFlow<Any?>()
                        }

                        method.returnType == String::class.java -> {
                            ""
                        }

                        method.returnType == Boolean::class.javaPrimitiveType || method.returnType == Boolean::class.java -> {
                            false
                        }

                        method.returnType == Long::class.javaPrimitiveType || method.returnType == Long::class.java -> {
                            0L
                        }

                        method.returnType == Int::class.javaPrimitiveType || method.returnType == Int::class.java -> {
                            0
                        }

                        List::class.java.isAssignableFrom(method.returnType) -> {
                            emptyList<Any?>()
                        }

                        Set::class.java.isAssignableFrom(method.returnType) -> {
                            emptySet<Any?>()
                        }

                        method.returnType == Void.TYPE || method.returnType == Unit::class.java -> {
                            Unit
                        }

                        else -> {
                            // For suspend functions returning List (erased to Object with Continuation param), return emptyList.
                            if (args != null && args.isNotEmpty() && method.name.startsWith("list")) {
                                emptyList<Any?>()
                            } else {
                                null
                            }
                        }
                    }
                },
            ),
        )
}
