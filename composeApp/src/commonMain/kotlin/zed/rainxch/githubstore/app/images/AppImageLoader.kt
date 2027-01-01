package zed.rainxch.githubstore.app.images

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.ktor3.asNetworkClient
import io.ktor.client.HttpClient
import zed.rainxch.core.presentation.components.createKomiImageLoader

@OptIn(ExperimentalCoilApi::class)
internal fun appImageLoader(
    context: PlatformContext,
    httpClient: () -> HttpClient,
): ImageLoader =
    createKomiImageLoader(
        context = context,
        networkFetcher = NetworkFetcher.Factory(networkClient = { CurrentNetworkClient(httpClient) }),
    )

// Coil's own Ktor fetcher keeps the first client it gets, which a proxy change closes.
@OptIn(ExperimentalCoilApi::class)
private class CurrentNetworkClient(
    private val httpClient: () -> HttpClient,
) : NetworkClient {
    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T = httpClient().asNetworkClient().executeRequest(request, block)
}
