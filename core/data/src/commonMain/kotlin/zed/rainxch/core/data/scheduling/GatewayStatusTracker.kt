package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.domain.scheduling.GatewayUiStatus

// Projects in-memory gateway state onto a single read-only UI status StateFlow.
internal class GatewayStatusTracker {
    private val _statusFlow = MutableStateFlow(GatewayUiStatus())
    val statusFlow: StateFlow<GatewayUiStatus> = _statusFlow.asStateFlow()

    @Suppress("LongParameterList")
    fun refresh(
        isAuthFrozen: Boolean,
        isAnonymousDirectRestricted: Boolean,
        isOfflineSuspended: Boolean,
        activeCooldowns: Int,
        trippedChannelCount: Int,
        hasResettableSoftState: Boolean,
        networkGeneration: Long,
    ) {
        val next =
            GatewayUiStatus(
                isAuthFrozen = isAuthFrozen,
                isAnonymousDirectRestricted = isAnonymousDirectRestricted,
                isOfflineSuspended = isOfflineSuspended,
                activeCooldowns = activeCooldowns,
                trippedChannelCount = trippedChannelCount,
                hasResettableSoftState = hasResettableSoftState,
                networkGeneration = networkGeneration,
            )
        if (_statusFlow.value != next) {
            _statusFlow.value = next
        }
    }
}
