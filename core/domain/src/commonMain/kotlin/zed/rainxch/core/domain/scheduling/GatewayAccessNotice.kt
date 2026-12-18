package zed.rainxch.core.domain.scheduling

sealed interface GatewayAccessNotice {
    data object AuthRequired : GatewayAccessNotice

    data class CooldownActive(
        val remainingMs: Long,
    ) : GatewayAccessNotice
}
