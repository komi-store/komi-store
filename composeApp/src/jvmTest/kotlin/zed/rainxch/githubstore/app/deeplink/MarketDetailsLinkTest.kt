package zed.rainxch.githubstore.app.deeplink

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.VisiblePackageEstimate
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class MarketDetailsLinkTest {
    @Test
    fun trackedAppOpensItsOwnPageOnItsForge() {
        assertEquals(
            GithubStoreGraph.DetailsScreen(
                repositoryId = 7L,
                owner = "acme",
                repo = "notes",
                sourceHost = "codeberg.org",
                packageName = PACKAGE_NAME,
            ),
            screenFor(tracked = trackedApp(), installedLabel = "Notes"),
        )
    }

    @Test
    fun untrackedAppOpensSearchWithItsName() {
        assertEquals(GithubStoreGraph.SearchScreen(initialQuery = "Notes"), screenFor(tracked = null, installedLabel = "Notes"))
    }

    @Test
    fun unknownAppOpensSearchWithThePackageName() {
        assertEquals(GithubStoreGraph.SearchScreen(initialQuery = PACKAGE_NAME), screenFor(tracked = null, installedLabel = null))
    }

    private fun screenFor(
        tracked: InstalledApp?,
        installedLabel: String?,
    ): GithubStoreGraph =
        runBlocking {
            DeepLinkDestination.MarketDetails(PACKAGE_NAME).toScreen(installedApps(tracked), scanner(installedLabel))
        }

    private fun installedApps(tracked: InstalledApp?): InstalledAppsRepository =
        Proxy.newProxyInstance(
            InstalledAppsRepository::class.java.classLoader,
            arrayOf(InstalledAppsRepository::class.java),
        ) { _, method, args ->
            check(method.name == "getAppByPackage") { "Unexpected call: ${method.name}" }
            tracked?.takeIf { it.packageName == args[0] }
        } as InstalledAppsRepository

    private fun scanner(label: String?): ExternalAppScanner =
        object : ExternalAppScanner {
            override suspend fun isPermissionGranted(): Boolean = true

            override suspend fun visiblePackageCountEstimate(): VisiblePackageEstimate = error("Not needed")

            override suspend fun snapshot(): List<ExternalAppCandidate> = error("Not needed")

            override suspend fun snapshotSingle(packageName: String): ExternalAppCandidate? =
                label?.let {
                    ExternalAppCandidate(
                        packageName = packageName,
                        appLabel = it,
                        versionName = "1.0",
                        versionCode = 1L,
                        signingFingerprint = null,
                        installerKind = InstallerKind.SIDELOAD,
                        manifestHint = null,
                        firstSeenAt = 0L,
                    )
                }
        }

    private fun trackedApp() =
        InstalledApp(
            packageName = PACKAGE_NAME,
            repoId = 7L,
            repoName = "notes",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://codeberg.org/acme/notes",
            installedVersion = "1.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Notes",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "",
            fileExtension = "apk",
            sourceHost = "codeberg.org",
        )

    private companion object {
        const val PACKAGE_NAME = "org.acme.notes"
    }
}
