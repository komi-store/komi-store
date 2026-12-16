package zed.rainxch.core.data.repository

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.settings.ProxyConfig

internal val OFFLINE_PROXY = ProxyConfig.Http(host = "127.0.0.1", port = 9)

internal object NoopLogger : KomiStoreLogger {
    override fun debug(message: String) = Unit

    override fun info(message: String) = Unit

    override fun warn(
        message: String,
        throwable: Throwable?,
    ) = Unit

    override fun error(
        message: String,
        throwable: Throwable?,
    ) = Unit
}

internal fun testApp(
    packageName: String = "com.example.app",
    installed: String = "1.0.0",
    installedCode: Long = 100L,
): InstalledAppEntity =
    InstalledAppEntity(
        packageName = packageName,
        repoId = 42L,
        repoName = "repo",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://example.test/owner/repo",
        installedVersion = installed,
        installedAssetName = null,
        installedAssetUrl = null,
        latestVersion = null,
        latestAssetName = null,
        latestAssetUrl = null,
        latestAssetSize = null,
        appName = "App",
        installSource = InstallSource.THIS_APP,
        signingFingerprint = null,
        installedAt = 0L,
        lastCheckedAt = 0L,
        lastUpdatedAt = 0L,
        isUpdateAvailable = false,
        systemArchitecture = "AARCH64",
        fileExtension = "apk",
        installedVersionCode = installedCode,
    )
