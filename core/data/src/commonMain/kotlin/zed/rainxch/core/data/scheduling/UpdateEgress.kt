package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.network.BACKEND_ORIGIN

// Builds real per-hop egress descriptors carrying credential generations for isolation.
internal class UpdateEgress(
    private val credentialTracker: CredentialGenerationTracker,
) {
    fun backend(): NetworkEgress =
        NetworkEgress(
            host = BACKEND_HOST,
            credentialGroup = BACKEND_GROUP,
            trafficClass = NetworkTrafficClass.Metadata,
            source = NetworkSource.UpdateCheck,
        )

    fun github(): NetworkEgress =
        NetworkEgress(
            host = GITHUB_HOST,
            credentialGroup = credentialTracker.githubCredentialGroup(),
            trafficClass = NetworkTrafficClass.Metadata,
            source = NetworkSource.UpdateCheck,
        )

    fun forgejo(host: String): NetworkEgress {
        val normalized = host.trim().lowercase()
        return NetworkEgress(
            host = normalized,
            credentialGroup = credentialTracker.forgejoCredentialGroup(normalized),
            trafficClass = NetworkTrafficClass.Metadata,
            source = NetworkSource.UpdateCheck,
        )
    }

    fun isGithubAuthenticated(): Boolean = credentialTracker.isGithubAuthenticated()

    companion object {
        const val GITHUB_HOST = "api.github.com"
        const val BACKEND_GROUP = "backend"
        val BACKEND_HOST: String =
            BACKEND_ORIGIN
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
    }
}
