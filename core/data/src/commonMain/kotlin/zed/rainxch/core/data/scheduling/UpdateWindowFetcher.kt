package zed.rainxch.core.data.scheduling

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.update.SourceKind

internal enum class UpdateHopKind {
    Backend,
    GitHub,
    Forgejo,
}

internal data class UpdateHop(
    val kind: UpdateHopKind,
    val host: String,
)

internal data class RepoWindowTarget(
    val sourceHost: String? = null,
    val owner: String,
    val repo: String,
    val allowAnonGithubDirect: Boolean = false,
    val directGithubOnly: Boolean = false,
) {
    companion object {
        fun fromApp(app: InstalledAppEntity): RepoWindowTarget =
            RepoWindowTarget(
                sourceHost = app.sourceHost,
                owner = app.repoOwner,
                repo = app.repoName,
                allowAnonGithubDirect = true,
            )
    }
}

internal sealed interface WindowFetchResult {
    data class Releases(
        val releases: List<GithubRelease>,
        val sourceKind: SourceKind = SourceKind.GITHUB_DIRECT,
        val sourceHost: String? = null,
    ) : WindowFetchResult

    data class TerminalFailure(
        val failure: TaskFailure,
    ) : WindowFetchResult

    data object CheckDisabled : WindowFetchResult
}

// Executes the full route inside one call. Each hop is admitted by the gateway, and the lease is
// released before the loop advances to the next hop.
internal interface UpdateWindowFetcher {
    fun routeFor(target: RepoWindowTarget): List<UpdateHop> =
        when {
            target.sourceHost != null -> {
                listOf(UpdateHop(UpdateHopKind.Forgejo, target.sourceHost.trim().lowercase()))
            }

            target.directGithubOnly -> {
                listOf(UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST))
            }

            else -> {
                listOf(
                    UpdateHop(UpdateHopKind.Backend, UpdateEgress.BACKEND_HOST),
                    UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST),
                )
            }
        }

    fun routeFor(app: InstalledAppEntity): List<UpdateHop> = routeFor(RepoWindowTarget.fromApp(app))

    suspend fun fetchRawWindowWithCallbacks(
        target: RepoWindowTarget,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
        onWait: (TaskWaitReason) -> Unit = {},
        onGranted: () -> Unit = {},
        beforeNetwork: suspend () -> Boolean = { true },
    ): WindowFetchResult =
        fetchWindowWithCallbacks(
            app = syntheticEntityForTarget(target),
            context = context,
            onHostSelected = onHostSelected,
            onWait = onWait,
            onGranted = onGranted,
            beforeNetwork = beforeNetwork,
        )

    suspend fun fetchWindow(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
    ): WindowFetchResult =
        fetchRawWindowWithCallbacks(
            target = RepoWindowTarget.fromApp(app),
            context = context,
            onHostSelected = onHostSelected,
        )

    // Callback-carrying variant used by tests and legacy callers.
    suspend fun fetchWindowWithCallbacks(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit = {},
        onWait: (TaskWaitReason) -> Unit = {},
        onGranted: () -> Unit = {},
        beforeNetwork: suspend () -> Boolean = { true },
    ): WindowFetchResult = fetchWindow(app, context, onHostSelected)
}

private fun syntheticEntityForTarget(target: RepoWindowTarget): InstalledAppEntity =
    InstalledAppEntity(
        packageName = "repo:${target.sourceHost.orEmpty()}:${target.owner}/${target.repo}",
        repoId = 0L,
        repoName = target.repo,
        repoOwner = target.owner,
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "",
        installedVersion = "",
        installedAssetName = null,
        installedAssetUrl = null,
        latestVersion = null,
        latestAssetName = null,
        latestAssetUrl = null,
        latestAssetSize = null,
        appName = target.repo,
        installSource = zed.rainxch.core.domain.model.installation.InstallSource.THIS_APP,
        installedAt = 0L,
        lastCheckedAt = 0L,
        lastUpdatedAt = 0L,
        isUpdateAvailable = false,
        updateCheckEnabled = true,
        releaseNotes = "",
        systemArchitecture = "",
        fileExtension = "",
        signingFingerprint = null,
        sourceHost = target.sourceHost,
    )
