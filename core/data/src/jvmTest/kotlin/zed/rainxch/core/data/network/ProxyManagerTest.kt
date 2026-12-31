package zed.rainxch.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.ProxyRepository
import kotlin.test.Test
import kotlin.test.assertEquals

// ProxyManager loads once per process, so one test covers every outcome.
class ProxyManagerTest {
    @Test
    fun a_proxy_that_cannot_be_read_loads_as_system_and_does_not_block_the_next_one() =
        runBlocking {
            val saved = ProxyConfig.Http("127.0.0.1", 8080)
            val appScope = CoroutineScope(Dispatchers.Default)
            val flows = ProxyScope.entries.map(ProxyManager::configFlow)
            assertEquals(listOf(null, null, null), flows.map { it.value })

            ProxyManager.bootstrap(
                repository =
                    FakeProxyRepository(
                        mapOf(
                            ProxyScope.DISCOVERY to flow { error("storage is broken") },
                            ProxyScope.DOWNLOAD to flowOf(ProxyConfig.System),
                            ProxyScope.TRANSLATION to flowOf(saved),
                        ),
                    ),
                appScope = appScope,
            )

            val loaded = withTimeout(5_000) { combine(flows) { it.toList() }.first { null !in it } }
            assertEquals(listOf(ProxyConfig.System, ProxyConfig.System, saved), loaded)
            appScope.cancel()
        }

    private class FakeProxyRepository(
        private val configs: Map<ProxyScope, Flow<ProxyConfig>>,
    ) : ProxyRepository {
        override fun getProxyConfig(scope: ProxyScope): Flow<ProxyConfig> = configs.getValue(scope)

        override suspend fun setProxyConfig(
            scope: ProxyScope,
            config: ProxyConfig,
        ) = Unit

        override fun getMasterProxyConfig(): Flow<ProxyConfig?> = emptyFlow()

        override suspend fun setMasterProxyConfig(config: ProxyConfig) = Unit

        override fun getUseMaster(scope: ProxyScope): Flow<Boolean> = emptyFlow()

        override suspend fun setUseMaster(
            scope: ProxyScope,
            useMaster: Boolean,
        ) = Unit
    }
}
