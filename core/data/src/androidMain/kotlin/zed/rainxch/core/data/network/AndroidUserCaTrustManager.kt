package zed.rainxch.core.data.network

import co.touchlab.kermit.Logger
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal data class AndroidTlsChain(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
)

// Builds a composite X509TrustManager (System + AndroidCAStore) strictly for isolated clients
// talking to user-configured private Forgejo instances without relaxing app-wide network security.
internal object AndroidUserCaTrustManager {
    private val cached: AndroidTlsChain? by lazy { buildCompositeChainOrNull() }

    fun getOrNull(): AndroidTlsChain? = cached

    @Suppress("TooGenericExceptionCaught")
    private fun buildCompositeChainOrNull(): AndroidTlsChain? =
        try {
            val systemTm = defaultX509TrustManager(keyStore = null) ?: return null
            val androidStore =
                KeyStore.getInstance("AndroidCAStore").apply {
                    load(null)
                }
            val userAndSystemTm = defaultX509TrustManager(keyStore = androidStore) ?: return null
            val composite = CompositeX509TrustManager(listOf(systemTm, userAndSystemTm))
            val sslContext =
                SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(composite), null)
                }
            AndroidTlsChain(
                socketFactory = sslContext.socketFactory,
                trustManager = composite,
            )
        } catch (t: Throwable) {
            Logger.w(t) { "Failed to initialize AndroidCAStore composite TrustManager; falling back to system CAs" }
            null
        }

    private fun defaultX509TrustManager(keyStore: KeyStore?): X509TrustManager? {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }

    private class CompositeX509TrustManager(
        private val delegates: List<X509TrustManager>,
    ) : X509TrustManager {
        private val accepted: Array<X509Certificate> =
            delegates
                .flatMap { it.acceptedIssuers.toList() }
                .distinct()
                .toTypedArray()

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            verifyWithAny { it.checkClientTrusted(chain, authType) }
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            verifyWithAny { it.checkServerTrusted(chain, authType) }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = accepted

        private fun verifyWithAny(check: (X509TrustManager) -> Unit) {
            var lastError: CertificateException? = null
            for (delegate in delegates) {
                try {
                    check(delegate)
                    return
                } catch (e: CertificateException) {
                    lastError = e
                }
            }
            throw lastError ?: CertificateException("No trust manager accepted certificate chain")
        }
    }
}
