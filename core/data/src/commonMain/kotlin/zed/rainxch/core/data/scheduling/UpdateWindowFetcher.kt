package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure

internal enum class UpdateHopKind {
    Backend,
    GitHub,
    Forgejo,
}

internal data class UpdateHop(
    val kind: UpdateHopKind,
    val host: String,
)

internal sealed interface WindowHopResult {
    data class Releases(
        val releases: List<GithubRelease>,
    ) : WindowHopResult

    data class SwitchHop(
        val code: FailureCode,
        val retryAfterMs: Long? = null,
    ) : WindowHopResult

    data class DeferUntil(
        val monotonicAtMs: Long,
        val reason: String,
    ) : WindowHopResult

    data class WaitSignal(
        val bucketId: String,
        val reason: String,
    ) : WindowHopResult

    data class TerminalFailure(
        val failure: TaskFailure,
    ) : WindowHopResult
}

// Single-hop adapter seam: each call executes at most one admitted hop and releases its network
// lease before returning, so the coordinator drives unidirectional hopIndex progression.
internal interface UpdateWindowFetcher {
    fun routeFor(app: InstalledAppEntity): List<UpdateHop>

    suspend fun fetchHop(
        app: InstalledAppEntity,
        hopIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
    ): WindowHopResult
}
