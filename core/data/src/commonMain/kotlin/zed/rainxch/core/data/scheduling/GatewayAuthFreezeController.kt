package zed.rainxch.core.data.scheduling

import zed.rainxch.core.domain.scheduling.AuthFreezeController
import zed.rainxch.core.domain.scheduling.AuthFreezeHandle

internal class GatewayAuthFreezeController(
    private val gateway: NetworkGateway,
) : AuthFreezeController {
    override suspend fun acquireAuthFreeze(): AuthFreezeHandle {
        val lease = gateway.acquireAuthFreeze()
        return object : AuthFreezeHandle {
            override val isActive: Boolean
                get() = lease.isActive

            override suspend fun release() {
                lease.release()
            }
        }
    }
}
