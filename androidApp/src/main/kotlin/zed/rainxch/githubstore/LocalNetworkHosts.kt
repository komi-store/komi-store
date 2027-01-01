package zed.rainxch.githubstore

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import zed.rainxch.core.data.network.LocalNetworkHostResolver
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import java.util.concurrent.atomic.AtomicLong

private data class ConfiguredLanCandidates(
    val explicitCandidates: List<String>,
    val usesSystemProxy: Boolean,
)

internal fun localNetworkHosts(
    context: Context,
    tweaksRepository: TweaksRepository,
    hostTokenRepository: HostTokenRepository,
    mirrorRepository: MirrorRepository,
): Flow<Set<String>> {
    val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
    val proxyState =
        combine(ProxyScope.entries.map(ProxyManager::configFlow)) { configs ->
            val explicitHosts =
                configs.mapNotNull { config ->
                    when (config) {
                        is ProxyConfig.Http -> config.host
                        is ProxyConfig.Socks -> config.host
                        ProxyConfig.None, ProxyConfig.System, null -> null
                    }
                }
            val usesSystemProxy = configs.any { it == ProxyConfig.System }
            explicitHosts to usesSystemProxy
        }
    val tokenHosts = hostTokenRepository.observeAll().map { tokens -> tokens.map { it.host } }
    val customMirrorTemplate = mirrorRepository.observeCustomTemplate().map { it.takeIf(String::isNotBlank) }
    val auxHosts =
        combine(tweaksRepository.getCustomForgeHosts(), translationHost(tweaksRepository), tokenHosts, customMirrorTemplate) {
            forges,
            translation,
            tokens,
            mirrorTemplate,
            ->
            forges + tokens + listOfNotNull(translation, mirrorTemplate)
        }
    val configured =
        combine(proxyState, auxHosts) { (proxies, usesSystemProxy), others ->
            ConfiguredLanCandidates(
                explicitCandidates = proxies + others,
                usesSystemProxy = usesSystemProxy,
            )
        }
    return combine(configured, defaultNetworkChanges(connectivityManager)) { candidates, _ ->
        val systemProxyHost =
            if (candidates.usesSystemProxy) {
                runCatching { connectivityManager?.defaultProxy?.host }.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        val allCandidates = candidates.explicitCandidates + listOfNotNull(systemProxyHost)
        allCandidates
            .mapNotNull(LocalNetworkHostResolver::extractHost)
            .distinct()
            .filter { host -> LocalNetworkHostResolver.isLocalNetworkHost(host) }
            .toSet()
    }.distinctUntilChanged()
        .flowOn(Dispatchers.IO)
}

private fun translationHost(tweaksRepository: TweaksRepository): Flow<String?> =
    combine(
        tweaksRepository.getTranslationProvider(),
        tweaksRepository.getLibreTranslateBaseUrl(),
        tweaksRepository.getOpenAiBaseUrl(),
    ) { provider, libreUrl, openAiUrl ->
        when (provider) {
            TranslationProvider.LIBRE_TRANSLATE -> libreUrl
            TranslationProvider.OPENAI_COMPATIBLE -> openAiUrl
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

@SuppressLint("MissingPermission")
private fun defaultNetworkChanges(connectivityManager: ConnectivityManager?): Flow<Long> =
    callbackFlow {
        val generation = AtomicLong(0L)
        val _ = trySend(generation.get())
        if (connectivityManager == null) {
            awaitClose {}
            return@callbackFlow
        }
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val _ = trySend(generation.incrementAndGet())
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) {
                    val _ = trySend(generation.incrementAndGet())
                }

                override fun onLost(network: Network) {
                    val _ = trySend(generation.incrementAndGet())
                }
            }
        val registered = runCatching { connectivityManager.registerDefaultNetworkCallback(callback) }.isSuccess
        awaitClose {
            if (registered) {
                val _ = runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            }
        }
    }.conflate()
