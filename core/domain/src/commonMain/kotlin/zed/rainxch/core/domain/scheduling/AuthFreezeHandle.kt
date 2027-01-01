package zed.rainxch.core.domain.scheduling

interface AuthFreezeHandle {
    val isActive: Boolean

    suspend fun release()
}
