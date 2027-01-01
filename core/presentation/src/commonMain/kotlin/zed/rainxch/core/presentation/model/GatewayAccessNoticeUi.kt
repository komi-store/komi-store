package zed.rainxch.core.presentation.model

import androidx.compose.runtime.Immutable
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice

@Immutable
sealed interface GatewayAccessNoticeUi {
    @Immutable
    data object AuthRequired : GatewayAccessNoticeUi

    @Immutable
    data class CooldownActive(
        val remainingMs: Long,
        val host: String? = null,
    ) : GatewayAccessNoticeUi
}

fun GatewayAccessNotice.toUi(): GatewayAccessNoticeUi =
    when (this) {
        GatewayAccessNotice.AuthRequired -> GatewayAccessNoticeUi.AuthRequired
        is GatewayAccessNotice.CooldownActive -> GatewayAccessNoticeUi.CooldownActive(remainingMs, host)
    }
