package zed.rainxch.core.data.scheduling

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.HostTokenRepositoryImpl
import zed.rainxch.core.data.repository.ProxyRepositoryImpl
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ControlAndSoftResetTest {
    @Test
    fun test_g_host_token_delete_immediately_cancels_in_flight_validation_for_that_host_only() =
        runBlocking {
            val tempDir = Files.createTempDirectory("host-token-cancel-test")
            val ksafe = KSafe(fileName = "tokens_test", baseDir = tempDir.toFile())
            val signals = ValidationSignals()
            val client = HttpClient(buildValidationMockEngine(signals))
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val gateway = newGateway(clock)
                val repo = HostTokenRepositoryImpl(ksafe = ksafe, httpClientProvider = { client }, gateway = gateway)

                val codebergJob = async { repo.validate("codeberg.org", "tok-cb") }
                val giteaJob = async { repo.validate("gitea.test", "tok-gt") }
                withTimeout(3_000L) {
                    signals.codebergEntered.await()
                    signals.giteaEntered.await()
                }

                repo.delete("codeberg.org")
                assertTrue(withTimeout(3_000L) { signals.codebergCancelled.await() })
                var cancelledExceptionThrown = false
                try {
                    codebergJob.await()
                } catch (_: CancellationException) {
                    cancelledExceptionThrown = true
                }
                assertTrue(cancelledExceptionThrown)

                signals.releaseGitea.complete(Unit)
                val giteaResult = withTimeout(3_000L) { giteaJob.await() }
                assertTrue(giteaResult.isSuccess)
                assertEquals("gt", giteaResult.getOrNull()?.login)
            } finally {
                client.close()
                tempDir.toFile().deleteRecursively()
            }
        }

    private class ValidationSignals {
        val codebergEntered = CompletableDeferred<Unit>()
        val giteaEntered = CompletableDeferred<Unit>()
        val releaseGitea = CompletableDeferred<Unit>()
        val codebergCancelled = CompletableDeferred<Boolean>()
    }

    private fun buildValidationMockEngine(signals: ValidationSignals): MockEngine =
        MockEngine { request ->
            when (request.url.host) {
                "codeberg.org" -> {
                    signals.codebergEntered.complete(Unit)
                    try {
                        delay(60_000L)
                    } catch (e: CancellationException) {
                        signals.codebergCancelled.complete(true)
                        throw e
                    }
                    respond("""{"login":"cb"}""", HttpStatusCode.OK)
                }

                "gitea.test" -> {
                    signals.giteaEntered.complete(Unit)
                    signals.releaseGitea.await()
                    respond("""{"login":"gt"}""", HttpStatusCode.OK)
                }

                else -> {
                    respond("{}", HttpStatusCode.OK)
                }
            }
        }

    @Test
    fun test_g_proxy_repository_changes_advance_gateway_network_generation() =
        runBlocking {
            val tempDir = Files.createTempDirectory("proxy-repo-gen-test")
            val ksafe = KSafe(fileName = "proxy_test", baseDir = tempDir.toFile())
            val dataStore = InMemoryPreferencesDataStore()
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val gateway = newGateway(clock)
            val savedConfigs = ProxyScope.entries.associateWith { ProxyManager.currentConfig(it) }
            val savedMirror = ProxyManager.currentMirror()
            val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                ProxyScope.entries.forEach { ProxyManager.setConfig(it, ProxyConfig.System) }
                ProxyManager.setMirror(null)
                GatewayNetworkGenerationBridge(
                    gateway = gateway,
                    scope = bridgeScope,
                    logger = NoOpLogger,
                )
                val repo =
                    ProxyRepositoryImpl(
                        ksafe = ksafe,
                        legacyDataStore = dataStore,
                        logger = NoOpLogger,
                    )
                val gen0 = gateway.networkGeneration

                repo.setProxyConfig(ProxyScope.DISCOVERY, ProxyConfig.Http("127.0.0.1", 8080))
                val gen1 = gateway.networkGeneration
                assertEquals(gen0 + 1, gen1, "setProxyConfig must advance networkGeneration exactly once via the bridge")

                repo.setProxyConfig(ProxyScope.DISCOVERY, ProxyConfig.Http("127.0.0.1", 8080))
                assertEquals(gen1, gateway.networkGeneration, "saving the same proxy value must not advance generation")

                repo.setMasterProxyConfig(ProxyConfig.Socks("127.0.0.1", 1080))
                assertEquals(
                    gen1,
                    gateway.networkGeneration,
                    "setMasterProxyConfig only persists; the bridge advances when scopes apply it",
                )

                repo.setUseMaster(ProxyScope.DOWNLOAD, true)
                assertEquals(
                    gen1,
                    gateway.networkGeneration,
                    "setUseMaster only persists; the bridge advances when scopes apply it",
                )

                repo.setProxyConfig(ProxyScope.DOWNLOAD, ProxyConfig.Socks("127.0.0.1", 1080))
                val gen2 = gateway.networkGeneration
                assertEquals(gen1 + 1, gen2)
                repo.setProxyConfig(ProxyScope.TRANSLATION, ProxyConfig.Socks("127.0.0.1", 1080))
                val gen3 = gateway.networkGeneration
                assertEquals(gen2 + 1, gen3)
                assertTrue(
                    gen3 - gen0 <= ProxyScope.entries.size,
                    "applying one master proxy to every scope is bounded by one advance per scope",
                )
                assertEquals(gen3, gateway.statusFlow.value.networkGeneration)
            } finally {
                bridgeScope.cancel()
                ProxyScope.entries.forEach { ProxyManager.setConfig(it, savedConfigs.getValue(it)) }
                ProxyManager.setMirror(savedMirror)
                tempDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun proxy_manager_bootstrap_advances_generation_zero_or_one_time() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val savedConfigs = ProxyScope.entries.associateWith { ProxyManager.currentConfig(it) }
            val savedMirror = ProxyManager.currentMirror()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                ProxyScope.entries.forEach { ProxyManager.setConfig(it, ProxyConfig.System) }
                ProxyManager.setMirror(null)
                val gateway = newGateway(clock)
                GatewayNetworkGenerationBridge(gateway = gateway, scope = scope, logger = NoOpLogger)
                val gen0 = gateway.networkGeneration

                ProxyManager.bootstrap(
                    repository =
                        FakeProxyRepository(
                            ProxyScope.entries.associateWith { ProxyConfig.System },
                        ),
                    appScope = scope,
                )
                withTimeout(2_000L) { delay(10L) }
                assertEquals(gen0, gateway.networkGeneration, "an all-System bootstrap advances nothing")

                val custom =
                    mapOf(
                        ProxyScope.DISCOVERY to ProxyConfig.Http("127.0.0.1", 8080),
                        ProxyScope.DOWNLOAD to ProxyConfig.Socks("127.0.0.1", 1080),
                        ProxyScope.TRANSLATION to ProxyConfig.None,
                    )
                ProxyManager.bootstrap(repository = FakeProxyRepository(custom), appScope = scope)
                withTimeout(2_000L) {
                    while (ProxyScope.entries.any { ProxyManager.currentConfig(it) != custom.getValue(it) }) {
                        delay(5L)
                    }
                }
                assertEquals(
                    gen0 + 1,
                    gateway.networkGeneration,
                    "one bootstrap batch with multiple custom scopes advances at most once",
                )
            } finally {
                scope.cancel()
                ProxyScope.entries.forEach { ProxyManager.setConfig(it, savedConfigs.getValue(it)) }
                ProxyManager.setMirror(savedMirror)
            }
        }

    @Test
    fun test_g_gateway_ui_status_reflects_freeze_anon_restrict_trip_and_soft_reset() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 5_000L)
            val gateway = newGateway(clock)

            assertFalse(gateway.statusFlow.value.isAuthFrozen)
            assertFalse(gateway.statusFlow.value.isAnonymousDirectRestricted)
            assertEquals(0, gateway.statusFlow.value.trippedChannelCount)
            assertFalse(gateway.statusFlow.value.hasResettableSoftState)

            // 1. AuthFreeze activates isAuthFrozen while ControlPool AuthControl remains admitted.
            val freezeLease = gateway.acquireAuthFreeze()
            assertTrue(gateway.statusFlow.value.isAuthFrozen)
            val authCtrlAdmission =
                gateway.admit(
                    NetworkEgress(
                        host = "github.com",
                        credentialGroup = "auth:github.com",
                        trafficClass = NetworkTrafficClass.AuthControl,
                        source = NetworkSource.Auth,
                        sourceKey = "github.com",
                    ),
                    NetworkAttemptContext(operationId = "auth-ctrl-1", owner = "test", demand = TaskDemand.ForegroundNeeded),
                )
            gateway.release(assertIs<NetworkGateway.Admission.Grant>(authCtrlAdmission).lease)
            freezeLease.release()
            assertFalse(gateway.statusFlow.value.isAuthFrozen)

            // 2. Anonymous GitHub browse request flips isAnonymousDirectRestricted.
            val anonEgress =
                NetworkEgress(
                    host = "api.github.com",
                    credentialGroup = "github:anon",
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Browse,
                    sourceKey = "api.github.com",
                )
            val anonAdmission =
                gateway.admit(
                    anonEgress,
                    NetworkAttemptContext(operationId = "anon-1", owner = "test", demand = TaskDemand.ForegroundNeeded),
                )
            val failFast = assertIs<NetworkGateway.Admission.FailFast>(anonAdmission)
            assertEquals(FailureCode.AuthRequired, failFast.code)
            assertTrue(gateway.statusFlow.value.isAnonymousDirectRestricted)

            // 3. Repeated hard failures trip channel and mark hasResettableSoftState.
            val flakyEgress =
                NetworkEgress(
                    host = "flaky.example",
                    credentialGroup = "cg:flaky",
                    trafficClass = NetworkTrafficClass.BatchScan,
                    source = NetworkSource.UpdateCheck,
                    sourceKey = "flaky.example",
                )
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) {
                gateway.reportSignal(flakyEgress, AdapterSignal.HardFail("boom", isConnectivityError = false))
            }
            assertEquals(1, gateway.statusFlow.value.trippedChannelCount)
            assertTrue(gateway.statusFlow.value.hasResettableSoftState)

            // 4. resetSoftState clears tripped channels and anon restriction back to healthy status.
            gateway.resetSoftState()
            val afterReset = gateway.statusFlow.value
            assertEquals(0, afterReset.trippedChannelCount)
            assertFalse(afterReset.isAnonymousDirectRestricted)
            assertFalse(afterReset.hasResettableSoftState)
        }

    private fun newGateway(clock: FakeMonotonicClock): DefaultNetworkGateway {
        val credentials = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
        )
    }

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    private class FakeProxyRepository(
        private val configs: Map<ProxyScope, ProxyConfig>,
    ) : ProxyRepository {
        override fun getProxyConfig(scope: ProxyScope): Flow<ProxyConfig> = flowOf(configs[scope] ?: ProxyConfig.System)

        override suspend fun setProxyConfig(
            scope: ProxyScope,
            config: ProxyConfig,
        ) = Unit

        override fun getMasterProxyConfig(): Flow<ProxyConfig?> = flowOf(null)

        override suspend fun setMasterProxyConfig(config: ProxyConfig) = Unit

        override fun getUseMaster(scope: ProxyScope): Flow<Boolean> = flowOf(false)

        override suspend fun setUseMaster(
            scope: ProxyScope,
            useMaster: Boolean,
        ) = Unit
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
}
