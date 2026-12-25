package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.StateFlow
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.UserSessionRepository

class GitHubClientProvider private constructor(
    private val boundClient: ProxyBoundHttpClient,
) {
    constructor(
        tokenStore: TokenStore,
        rateLimitRepository: RateLimitRepository,
        userSessionRepository: UserSessionRepository,
        hostTokenRepository: HostTokenRepository,
        proxyConfigFlow: StateFlow<ProxyConfig>,
    ) : this(
        boundClient =
            ProxyBoundHttpClient(proxyConfigFlow = proxyConfigFlow) { proxyConfig ->
                createGitHubHttpClient(
                    tokenStore = tokenStore,
                    rateLimitRepository = rateLimitRepository,
                    userSessionRepository = userSessionRepository,
                    hostTokenRepository = hostTokenRepository,
                    proxyConfig = proxyConfig,
                )
            },
    )

    val client: HttpClient get() = boundClient.client

    fun close() {
        boundClient.close()
    }

    companion object {
        fun fixed(client: HttpClient): GitHubClientProvider = GitHubClientProvider(boundClient = ProxyBoundHttpClient.fixed(client))
    }
}
