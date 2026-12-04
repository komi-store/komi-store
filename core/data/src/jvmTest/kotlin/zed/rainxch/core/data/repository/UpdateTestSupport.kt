package zed.rainxch.core.data.repository

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.DesktopDigestVerifier
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.PackageMonitor

// The proxy points at a discard port on purpose: construction is pure wiring, and any request that
// ever leaves one of these clients fails at once instead of hitting a real host.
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

// Records every installed-package lookup and runs the test's hook, so a test can tell "went to the
// device" from "answered from the row".
internal class FakePackageMonitor(
    private val info: SystemPackageInfo? = null,
    private val onLookup: suspend () -> Unit = {},
) : PackageMonitor {
    val lookups = mutableListOf<String>()

    override suspend fun isPackageInstalled(packageName: String): Boolean = info != null

    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? {
        lookups += packageName
        onLookup()
        return info
    }

    override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

    override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

    override fun canEnumerateInstalledPackages(): Boolean = false
}

// Records every hash and runs the test's hook, so a test can prove the forced path never hashed
// and can interleave a concurrent write with the evidence work.
internal class FakeDigestVerifier(
    private val digest: String? = null,
) : DigestVerifier {
    val computed = mutableListOf<String>()
    var onCompute: (suspend () -> Unit)? = null

    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = digest

    override suspend fun computeSha256(filePath: String): String? {
        computed += filePath
        onCompute?.invoke()
        return digest
    }
}

internal fun testRepository(
    db: AppDatabase,
    packageMonitor: PackageMonitor = FakePackageMonitor(),
    digestVerifier: DigestVerifier = DesktopDigestVerifier(),
    logger: KomiStoreLogger = NoopLogger,
): InstalledAppsRepositoryImpl =
    InstalledAppsRepositoryImpl(
        database = db,
        installedAppsDao = db.installedAppDao,
        historyDao = db.updateHistoryDao,
        installer = TestInstaller(),
        clientProvider =
            GitHubClientProvider(
                tokenStore = TestTokenStore(),
                rateLimitRepository = TestRateLimitRepository(),
                userSessionRepository = TestUserSessionRepository(),
                hostTokenRepository = TestHostTokenRepository(),
                proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
            ),
        backendApiClient =
            BackendApiClient(
                proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
                tokenStore = TestTokenStore(),
            ),
        forgejoClientRegistry =
            ForgejoClientRegistry(
                proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
                hostTokenRepository = TestHostTokenRepository(),
            ),
        packageMonitor = packageMonitor,
        digestVerifier = digestVerifier,
        logger = logger,
    )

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

internal fun testPackageInfo(
    packageName: String = "com.example.app",
    versionName: String = "1.0.0",
    versionCode: Long = 100L,
    apkPath: String? = "/data/app/$packageName/base.apk",
): SystemPackageInfo =
    SystemPackageInfo(
        packageName = packageName,
        versionName = versionName,
        versionCode = versionCode,
        isInstalled = true,
        signingFingerprint = null,
        apkPath = apkPath,
    )

internal fun testAsset(
    id: Long,
    tag: String = "2.0.0",
    name: String = "app.apk",
    digest: String? = null,
    size: Long = 1024L,
): GithubAsset =
    GithubAsset(
        id = id,
        name = name,
        contentType = "application/vnd.android.package-archive",
        size = size,
        downloadUrl = "https://example.test/$tag/$name",
        digest = digest,
    )

internal fun testRelease(
    id: Long,
    tag: String,
    publishedAt: String,
    assets: List<GithubAsset> = listOf(testAsset(id = id * 10, tag = tag)),
    isPrerelease: Boolean = false,
    description: String = "notes for $tag",
): GithubRelease =
    GithubRelease(
        id = id,
        tagName = tag,
        name = tag,
        publishedAt = publishedAt,
        description = description,
        assets = assets,
        tarballUrl = "",
        zipballUrl = "",
        htmlUrl = "",
        isPrerelease = isPrerelease,
    )

private class TestInstaller : Installer {
    override suspend fun isSupported(extOrMime: String): Boolean = true

    override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

    override suspend fun install(
        filePath: String,
        extOrMime: String,
    ): InstallOutcome = InstallOutcome.COMPLETED

    override fun uninstall(packageName: String) = Unit

    override fun isAssetInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

    override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()

    override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.AARCH64

    override fun isObtainiumInstalled(): Boolean = false

    override fun openInObtainium(
        repoOwner: String,
        repoName: String,
        onOpenInstaller: () -> Unit,
    ) = Unit

    override fun isAppManagerInstalled(): Boolean = false

    override fun openInAppManager(
        filePath: String,
        onOpenInstaller: () -> Unit,
    ) = Unit

    override fun getApkInfoExtractor(): InstallerInfoExtractor =
        object : InstallerInfoExtractor {
            override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? = null
        }

    override fun openApp(packageName: String): Boolean = false

    override fun openWithExternalInstaller(filePath: String) = Unit
}

private class TestTokenStore : TokenStore {
    override fun tokenFlow(): kotlinx.coroutines.flow.Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

    override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

    override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

    override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

    override suspend fun clear() = Unit

    override suspend fun isTokenExpired(): Boolean = false
}

private class TestRateLimitRepository : RateLimitRepository {
    override val rateLimitState: StateFlow<RateLimitInfo?> = MutableStateFlow(null)

    override val rateLimitExhaustedEvent: SharedFlow<RateLimitInfo> = MutableSharedFlow()

    override fun updateRateLimit(
        rateLimitInfo: RateLimitInfo?,
        notifyExhausted: Boolean,
    ) = Unit

    override fun getCurrentRateLimit(): RateLimitInfo? = null

    override fun isCurrentlyLimited(): Boolean = false

    override fun clear() = Unit
}

private class TestUserSessionRepository : UserSessionRepository {
    override fun isUserLoggedIn(): kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false)

    override fun getUser(): kotlinx.coroutines.flow.Flow<UserProfile?> = kotlinx.coroutines.flow.flowOf(null)

    override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

    override val lastKnownSession: SessionSnapshot? = null

    override suspend fun primeSession() = Unit

    override fun clearLastKnownSession() = Unit

    override val sessionExpiredEvent: SharedFlow<Unit> = MutableSharedFlow()

    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

    override suspend fun logout() = Unit
}

private class TestHostTokenRepository : HostTokenRepository {
    override fun observeAll(): kotlinx.coroutines.flow.Flow<List<HostToken>> = emptyFlow()

    override suspend fun get(host: String): HostToken? = null

    override suspend fun set(
        host: String,
        token: String,
        displayName: String?,
    ) = Unit

    override suspend fun delete(host: String) = Unit

    override suspend fun validate(
        host: String,
        token: String,
    ): Result<TokenValidation> =
        Result.success(
            TokenValidation(login = null, scopes = emptyList(), rateLimitRemaining = null),
        )
}
