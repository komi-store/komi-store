package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import zed.rainxch.core.domain.model.settings.ProxyConfig

internal actual fun OkHttpClient.Builder.applyPlatformTls() = Unit

actual fun createPlatformHttpClient(
    proxyConfig: ProxyConfig,
    maxRequests: Int?,
    maxRequestsPerHost: Int?,
    trustUserCertificates: Boolean,
): HttpClient =
    HttpClient(OkHttp) {
        engine {
            config {
                applyPlatformTls()
                if (trustUserCertificates) {
                    AndroidUserCaTrustManager.getOrNull()?.let { chain ->
                        sslSocketFactory(chain.socketFactory, chain.trustManager)
                    }
                }
                OkHttpClientSupport.configureProxy(this, proxyConfig)
                if (maxRequests != null || maxRequestsPerHost != null) {
                    val customDispatcher =
                        Dispatcher().apply {
                            if (maxRequests != null) this.maxRequests = maxRequests
                            if (maxRequestsPerHost != null) this.maxRequestsPerHost = maxRequestsPerHost
                        }
                    dispatcher(customDispatcher)
                }
            }
        }
    }
