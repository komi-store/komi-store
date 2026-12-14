package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason

internal enum class UpdateHopKind {
    Backend,
    GitHub,
    Forgejo,
}

internal data class UpdateHop(
    val kind: UpdateHopKind,
    val host: String,
)

internal sealed interface WindowFetchResult {
    data class Releases(
        val releases: List<GithubRelease>,
    ) : WindowFetchResult

    data class TerminalFailure(
        val failure: TaskFailure,
    ) : WindowFetchResult

    data object CheckDisabled : WindowFetchResult
}

// Executes the full route inside one call. Each hop is admitted by the gateway, and the lease is
// released before the loop advances to the next hop.
internal interface UpdateWindowFetcher {
    fun routeFor(app: InstalledAppEntity): List<UpdateHop>

    suspend fun fetchWindow(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
    ): WindowFetchResult

    // Callback-carrying variant used by the checker. Fakes that only implement fetchWindow inherit
    // this delegation, so their signatures stay untouched.
    suspend fun fetchWindowWithCallbacks(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
        onWait: (TaskWaitReason) -> Unit = {},
        onGranted: () -> Unit = {},
        beforeNetwork: suspend () -> Boolean = { true },
    ): WindowFetchResult = fetchWindow(app, context, onHostSelected)
}
