package zed.rainxch.core.data.scheduling

interface AuthFreezeLease {
    val scope: Scope
    val isActive: Boolean

    suspend fun release()

    enum class Scope {
        GitHubApi,
    }
}
