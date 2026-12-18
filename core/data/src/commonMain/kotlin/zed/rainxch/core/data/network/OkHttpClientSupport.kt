package zed.rainxch.core.data.network

import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import zed.rainxch.core.data.download.DownloadHttpCall
import zed.rainxch.core.data.download.DownloadHttpRequest
import zed.rainxch.core.data.download.DownloadHttpResponse
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.util.concurrent.TimeUnit

internal expect fun OkHttpClient.Builder.applyPlatformTls()

// Shared OkHttp proxy, TLS, request header and DownloadHttpCall factory used across JVM/Android
// Ktor engines and asset downloaders.
@Suppress("TooGenericExceptionCaught")
internal object OkHttpClientSupport {
    private const val CONNECT_TIMEOUT_SECONDS = 30L
    private const val READ_WRITE_TIMEOUT_SECONDS = 60L

    fun configureProxy(
        builder: OkHttpClient.Builder,
        config: ProxyConfig,
    ) {
        when (config) {
            is ProxyConfig.None -> {
                builder.proxy(Proxy.NO_PROXY)
            }

            is ProxyConfig.System -> {
                builder.proxySelector(ProxySelector.getDefault())
            }

            is ProxyConfig.Http -> {
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(config.host, config.port)))
                val username = config.username
                if (!username.isNullOrEmpty()) {
                    val password = config.password.orEmpty()
                    builder.proxyAuthenticator { _, response ->
                        if (response.request.header("Proxy-Authorization") != null) {
                            null
                        } else {
                            response.request
                                .newBuilder()
                                .header("Proxy-Authorization", Credentials.basic(username, password))
                                .build()
                        }
                    }
                }
            }

            is ProxyConfig.Socks -> {
                val username = config.username
                if (!username.isNullOrEmpty()) {
                    builder.proxy(Proxy.NO_PROXY)
                    builder.socketFactory(
                        Socks5AuthSocketFactory(
                            proxyHost = config.host,
                            proxyPort = config.port,
                            username = username,
                            password = config.password,
                        ),
                    )
                } else {
                    builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(config.host, config.port)))
                }
            }
        }
    }

    fun configureDownloadBuilder(
        builder: OkHttpClient.Builder,
        config: ProxyConfig,
        connectTimeoutSeconds: Long = CONNECT_TIMEOUT_SECONDS,
        readWriteTimeoutSeconds: Long = READ_WRITE_TIMEOUT_SECONDS,
    ): OkHttpClient.Builder =
        builder
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readWriteTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(readWriteTimeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .apply {
                applyPlatformTls()
                configureProxy(this, config)
            }

    fun buildDownloadRequest(
        req: DownloadHttpRequest,
        githubToken: String?,
    ): Request =
        Request
            .Builder()
            .url(req.url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .apply {
                if (githubToken != null) {
                    header("Authorization", "Bearer $githubToken")
                    if (GithubAssetAuth.isGithubApiHost(req.url)) {
                        header("Accept", "application/octet-stream")
                    }
                }
                if (req.rangeHeader != null) header("Range", req.rangeHeader)
                if (req.forceCloseConnection) header("Connection", "close")
            }.build()

    fun wrapCall(call: Call): DownloadHttpCall = OkHttpDownloadCall(call)

    fun evictClientConnections(client: OkHttpClient) {
        try {
            client.connectionPool.evictAll()
        } catch (_: Exception) {
            // Best-effort pool cleanup on failed transfer.
        }
    }

    fun closeClient(client: OkHttpClient) {
        evictClientConnections(client)
        try {
            client.dispatcher.executorService.shutdown()
        } catch (_: Exception) {
            // Best-effort executor shutdown when swapping proxy clients.
        }
    }

    private class OkHttpDownloadCall(
        private val delegate: Call,
    ) : DownloadHttpCall {
        override fun execute(): DownloadHttpResponse = OkHttpDownloadResponse(delegate.execute())

        override fun cancel() {
            delegate.cancel()
        }

        override fun isCanceled(): Boolean = delegate.isCanceled()
    }

    private class OkHttpDownloadResponse(
        private val delegate: Response,
    ) : DownloadHttpResponse {
        override val statusCode: Int get() = delegate.code
        override val contentLength: Long get() = delegate.body.contentLength()

        override fun header(name: String): String? = delegate.header(name)

        override fun openBodyStream(): InputStream = delegate.body.byteStream()

        override fun close() {
            delegate.close()
        }
    }
}
