package zed.rainxch.core.domain.model.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class ProxyConfig {
    @Serializable
    @SerialName("none")
    data object None : ProxyConfig()

    @Serializable
    @SerialName("system")
    data object System : ProxyConfig()

    @Serializable
    @SerialName("http")
    data class Http(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
    ) : ProxyConfig()

    @Serializable
    @SerialName("socks")
    data class Socks(
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
    ) : ProxyConfig()
}
