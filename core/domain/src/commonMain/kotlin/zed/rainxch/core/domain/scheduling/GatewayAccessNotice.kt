package zed.rainxch.core.domain.scheduling

sealed interface GatewayAccessNotice {
    data object AuthRequired : GatewayAccessNotice

    data class CooldownActive(
        val remainingMs: Long,
        val host: String? = null,
    ) : GatewayAccessNotice
}

fun GatewayAccessNotice.shouldAutoClearOn(
    status: GatewayUiStatus,
    observedGenAtCreation: Long,
): Boolean =
    when (this) {
        GatewayAccessNotice.AuthRequired -> {
            !status.isAnonymousDirectRestricted
        }

        is GatewayAccessNotice.CooldownActive -> {
            status.activeCooldowns == 0 && status.networkGeneration >= observedGenAtCreation
        }
    }
