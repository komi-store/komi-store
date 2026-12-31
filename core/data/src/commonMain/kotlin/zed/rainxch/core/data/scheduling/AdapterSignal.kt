package zed.rainxch.core.data.scheduling

sealed interface AdapterSignal {
    data object Ok : AdapterSignal

    data class SoftGlitch(
        val reason: String,
    ) : AdapterSignal

    data class HardFail(
        val reason: String,
        val isConnectivityError: Boolean = false,
    ) : AdapterSignal

    data class RateLimited(
        val retryAfterHeader: String? = null,
        val retryAfterSeconds: Long? = null,
        val resetEpochSeconds: Long? = null,
        val httpDateHeader: String? = null,
        val remaining: Int? = null,
    ) : AdapterSignal

    data class TargetTerminal(
        val kind: TerminalKind,
    ) : AdapterSignal

    data class ZombieChanged(
        val delta: Int,
        val crashed: Boolean = false,
    ) : AdapterSignal

    enum class TerminalKind {
        TargetNotFound,
        AssetLinkExpired,
        Unauthorized,
        Forbidden,
        CleanCancelled,
    }
}
