package zed.rainxch.core.domain.scheduling

import kotlinx.coroutines.flow.StateFlow

interface GatewayStatusObserver {
    val statusFlow: StateFlow<GatewayUiStatus>
}
