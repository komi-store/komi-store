package zed.rainxch.core.domain.scheduling

data class GatewayUiStatus(
    val isAuthFrozen: Boolean = false,
    val isAnonymousDirectRestricted: Boolean = false,
    val isOfflineSuspended: Boolean = false,
    val activeCooldowns: Int = 0,
    val trippedChannelCount: Int = 0,
    val hasResettableSoftState: Boolean = false,
    val networkGeneration: Long = 0L,
)
