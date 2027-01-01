package zed.rainxch.githubstore.app.deeplink

import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.presentation.navigation.GithubStoreGraph

internal suspend fun DeepLinkDestination.MarketDetails.toScreen(
    installedAppsRepository: InstalledAppsRepository,
    externalAppScanner: ExternalAppScanner,
): GithubStoreGraph {
    val app = installedAppsRepository.getAppByPackage(packageName)
    return if (app != null) {
        GithubStoreGraph.DetailsScreen(
            repositoryId = app.repoId,
            owner = app.repoOwner,
            repo = app.repoName,
            sourceHost = app.sourceHost,
            packageName = app.packageName,
        )
    } else {
        val appName = externalAppScanner.snapshotSingle(packageName)?.appLabel
        GithubStoreGraph.SearchScreen(initialQuery = appName ?: packageName)
    }
}
