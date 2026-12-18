package zed.rainxch.core.data.scheduling

internal data class PackageTarget(
    val packageName: String,
    val sourceHost: String? = null,
) {
    val channelKey: String
        get() = sourceHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: DEFAULT_CHANNEL_KEY

    private companion object {
        const val DEFAULT_CHANNEL_KEY = "github"
    }
}
