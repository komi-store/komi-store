package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.OkHttpClient
import zed.rainxch.core.domain.model.settings.ProxyConfig

internal actual fun OkHttpClient.Builder.applyPlatformTls() {
    buildOsTrustChainOrNull()?.let { chain ->
        sslSocketFactory(chain.socketFactory, chain.trustManager)
    }
}

actual fun createPlatformHttpClient(proxyConfig: ProxyConfig): HttpClient =
    HttpClient(OkHttp) {
        engine {
            config {
                applyPlatformTls()
                OkHttpClientSupport.configureProxy(this, proxyConfig)
            }
        }
    }
