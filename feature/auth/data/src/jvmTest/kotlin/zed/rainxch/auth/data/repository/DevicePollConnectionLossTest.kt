package zed.rainxch.auth.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.auth.data.network.GitHubAuthApi
import zed.rainxch.auth.data.network.WebAuthApi
import zed.rainxch.auth.domain.repository.AuthPath
import zed.rainxch.auth.domain.repository.DevicePollResult
import zed.rainxch.auth.domain.repository.PollOutcome
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DevicePollConnectionLossTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun a_poll_without_a_connection_keeps_the_sign_in_waiting_on_its_path() =
        runBlocking {
            val closedPort = ServerSocket(0).use { it.localPort }
            val api = GitHubAuthApi(MutableStateFlow(ProxyConfig.Http(host = "127.0.0.1", port = closedPort)), appScope)
            val repository = AuthenticationRepositoryImpl(EmptyTokenStore, SilentLogger, api, WebAuthApi(api))

            for (path in AuthPath.entries) {
                assertEquals(PollOutcome(DevicePollResult.Pending, path), repository.pollDeviceTokenOnce("device-code", path))
            }
        }

    private object EmptyTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flowOf(null)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }

    private object SilentLogger : KomiStoreLogger {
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
