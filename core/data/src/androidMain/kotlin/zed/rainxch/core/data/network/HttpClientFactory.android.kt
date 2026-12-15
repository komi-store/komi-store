package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Credentials
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector

@Suppress("LongMethod")
actual fun createPlatformHttpClient(proxyConfig: ProxyConfig): HttpClient =
    HttpClient(OkHttp) {
        engine {
            when (proxyConfig) {
                is ProxyConfig.None -> {
                    proxy = Proxy.NO_PROXY
                }

                is ProxyConfig.System -> {
                    config {
                        proxySelector(ProxySelector.getDefault())
                    }
                }

                is ProxyConfig.Http -> {
                    proxy =
                        Proxy(
                            Proxy.Type.HTTP,
                            InetSocketAddress.createUnresolved(proxyConfig.host, proxyConfig.port),
                        )
                    val username = proxyConfig.username
                    if (!username.isNullOrEmpty()) {
                        val password = proxyConfig.password.orEmpty()
                        config {
                            proxyAuthenticator { _, response ->
                                if (response.request.header("Proxy-Authorization") != null) {
                                    return@proxyAuthenticator null
                                }
                                response.request
                                    .newBuilder()
                                    .header(
                                        "Proxy-Authorization",
                                        Credentials.basic(username, password),
                                    ).build()
                            }
                        }
                    }
                }

                is ProxyConfig.Socks -> {
                    val username = proxyConfig.username
                    if (!username.isNullOrEmpty()) {
                        proxy = Proxy.NO_PROXY
                        config {
                            socketFactory(
                                Socks5AuthSocketFactory(
                                    proxyHost = proxyConfig.host,
                                    proxyPort = proxyConfig.port,
                                    username = username,
                                    password = proxyConfig.password,
                                ),
                            )
                        }
                    } else {
                        proxy =
                            Proxy(
                                Proxy.Type.SOCKS,
                                InetSocketAddress.createUnresolved(proxyConfig.host, proxyConfig.port),
                            )
                    }
                }
            }
        }
    }
