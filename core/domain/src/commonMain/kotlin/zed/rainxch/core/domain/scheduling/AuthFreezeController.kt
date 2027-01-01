package zed.rainxch.core.domain.scheduling

interface AuthFreezeController {
    suspend fun acquireAuthFreeze(): AuthFreezeHandle
}
