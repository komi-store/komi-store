package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.DesktopDigestVerifier
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.FakeWindowFetcher
import zed.rainxch.core.data.scheduling.GatewayWindowFetcher
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.PackageTarget
import zed.rainxch.core.data.scheduling.UpdateEgress
import zed.rainxch.core.data.scheduling.UpdateTasksImpl
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.PackageMonitor

// Discard port proxy ensures test clients fail immediately if any call escapes the faked seam.
internal val OFFLINE_PROXY = ProxyConfig.Http(host = "127.0.0.1", port = 9)

internal val testAppScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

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

@Suppress("LongParameterList", "LongMethod")
internal fun testRepository(
    db: AppDatabase,
    packageMonitor: PackageMonitor = FakePackageMonitor(),
    digestVerifier: DigestVerifier = DesktopDigestVerifier(),
    logger: KomiStoreLogger = NoopLogger,
    windowFetcher: UpdateWindowFetcher? = null,
    applicationScope: CoroutineScope = testAppScope,
    monotonicClock: MonotonicClock = FakeMonotonicClock(),
    gateway: NetworkGateway? = null,
    diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    tokenStore: TokenStore = FakeTokenStore(),
    backendApiClientOverride: BackendApiClient? = null,
    httpClientOverride: HttpClient? = null,
): InstalledAppsRepositoryImpl {
    val hostTokenRepo = FakeHostTokenRepository()
    val updateStore = UpdateStore(db, diagnosticReporter)
    val clientProvider =
        GitHubClientProvider(
            tokenStore = tokenStore,
            rateLimitRepository = FakeRateLimitRepository(),
            userSessionRepository = TestUserSessionRepository(),
            hostTokenRepository = hostTokenRepo,
            proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
        )
    val backendApiClient =
        backendApiClientOverride
            ?: BackendApiClient(
                proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
                tokenStore = tokenStore,
            )
    val forgejoRegistry =
        ForgejoClientRegistry(
            proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
            hostTokenRepository = hostTokenRepo,
        )
    val effectiveWindowFetcher =
        windowFetcher
            ?: if (backendApiClientOverride != null || httpClientOverride != null) {
                val tracker = CredentialGenerationTracker(tokenStore, hostTokenRepo)
                GatewayWindowFetcher(
                    backendApiClient = backendApiClient,
                    githubClient = { httpClientOverride ?: clientProvider.client },
                    forgejoClientRegistry = forgejoRegistry,
                    gateway = gateway ?: DirectGrantTestGateway,
                    updateEgress = UpdateEgress(tracker),
                    logger = logger,
                )
            } else {
                FakeWindowFetcher()
            }
    val runner =
        InstalledAppsWindowCheckRunner(
            installedAppsDao = db.installedAppDao,
            installer = TestInstaller(),
            clientProvider = clientProvider,
            backendApiClient = backendApiClient,
            forgejoClientRegistry = forgejoRegistry,
            packageMonitor = packageMonitor,
            digestVerifier = digestVerifier,
            logger = logger,
            windowFetcher = effectiveWindowFetcher,
            updateStore = updateStore,
            diagnosticReporter = diagnosticReporter,
            gateway = gateway,
            tokenStore = tokenStore,
            httpClientOverride = httpClientOverride,
            historyDao = db.updateHistoryDao,
            monotonicClock = monotonicClock,
            appScope = applicationScope,
        )
    val updateTasks =
        UpdateTasksImpl(
            scope = applicationScope,
            checker = runner,
            enabledPackages = {
                db.installedAppDao
                    .getAllInstalledApps()
                    .first()
                    .filter { it.updateCheckEnabled }
                    .map { PackageTarget(it.packageName, it.sourceHost) }
            },
            logger = logger.withTag("UpdateTasks"),
            monotonicClock = monotonicClock,
            gateway = gateway,
            reporter = diagnosticReporter,
        )
    return InstalledAppsRepositoryImpl(
        database = db,
        installedAppsDao = db.installedAppDao,
        historyDao = db.updateHistoryDao,
        updateStore = updateStore,
        windowCheckRunner = runner,
        updateTasks = updateTasks,
        logger = logger,
        diagnosticReporter = diagnosticReporter,
    )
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

private object DirectGrantTestGateway : NetworkGateway {
    override val config = NetworkGatewayConfig()
    override val availabilitySignals = MutableSharedFlow<Unit>()
    override val statusFlow =
        MutableStateFlow(
            zed.rainxch.core.domain.scheduling
                .GatewayUiStatus(),
        )
    override val networkGeneration = 0L

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission =
        if (egress.host == UpdateEgress.GITHUB_HOST && egress.credentialGroup.endsWith(":anon")) {
            NetworkGateway.Admission.FailFast(
                zed.rainxch.core.domain.scheduling.FailureCode.AuthRequired,
                reason = "anonymousGithubDisabled",
            )
        } else {
            NetworkGateway.Admission.Grant(NetworkGateway.Lease(1L))
        }

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) = Unit

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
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
