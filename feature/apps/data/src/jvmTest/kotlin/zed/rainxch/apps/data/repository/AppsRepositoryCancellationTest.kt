package zed.rainxch.apps.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.model.GithubRepoInfo
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.helpers.AppLauncher
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.ObservationFetchOptions
import zed.rainxch.core.domain.update.ObservationFetchOutcome
import zed.rainxch.core.domain.update.ReleaseObservationPort
import zed.rainxch.core.domain.update.RepoObservationTarget
import zed.rainxch.core.domain.update.SourceContractProfile
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppsRepositoryCancellationTest {
    @Test
    fun importNativeRethrowsCancellationInsteadOfRecordingFailedItem() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Boolean>()
            val fixture =
                createRepository {
                    entered.complete(Unit)
                    try {
                        delay(60_000L)
                    } catch (e: CancellationException) {
                        cancelled.complete(true)
                        throw e
                    }
                    null
                }
            try {
                val nativeJson =
                    """
                    {
                      "version": 1,
                      "apps": [
                        {
                          "packageName": "com.acme.demo",
                          "repoOwner": "acme",
                          "repoName": "demo",
                          "repoUrl": "https://github.com/acme/demo"
                        }
                      ]
                    }
                    """.trimIndent()
                val job = async { fixture.repo.importApps(nativeJson) }
                withTimeout(5_000L) { entered.await() }
                job.cancel()

                assertFailsWith<CancellationException> { job.await() }
                assertTrue(withTimeout(5_000L) { cancelled.await() })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun importObtainiumRethrowsCancellationInsteadOfRecordingFailedItem() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Boolean>()
            val fixture =
                createRepository {
                    entered.complete(Unit)
                    try {
                        delay(60_000L)
                    } catch (e: CancellationException) {
                        cancelled.complete(true)
                        throw e
                    }
                    null
                }
            try {
                val obtainiumJson =
                    """
                    {
                      "apps": [
                        {
                          "id": "com.acme.demo",
                          "url": "https://github.com/acme/demo",
                          "author": "acme",
                          "name": "demo"
                        }
                      ]
                    }
                    """.trimIndent()
                val job = async { fixture.repo.importApps(obtainiumJson) }
                withTimeout(5_000L) { entered.await() }
                job.cancel()

                assertFailsWith<CancellationException> { job.await() }
                assertTrue(withTimeout(5_000L) { cancelled.await() })
            } finally {
                fixture.close()
            }
        }

    @Test
    fun linkAppToRepoDoesNotClaimRollingTagForUnverifiedExternalInstall() =
        runBlocking {
            var savedApp: InstalledApp? = null
            val fixture =
                createRepository(
                    onSaveApp = { savedApp = it },
                    onPackageInfo = { pkg ->
                        SystemPackageInfo(
                            packageName = pkg,
                            versionName = "1.2.3",
                            versionCode = 123L,
                            isInstalled = true,
                            signingFingerprint = null,
                            lastUpdateTime = 9_999L,
                        )
                    },
                )
            try {
                fixture.repo.linkAppToRepo(
                    deviceApp =
                        DeviceApp(
                            packageName = "com.acme.rolling",
                            appName = "Rolling App",
                            versionName = "1.2.3",
                            versionCode = 123L,
                            signingFingerprint = null,
                        ),
                    repoInfo =
                        GithubRepoInfo(
                            id = 42L,
                            name = "rolling",
                            owner = "acme",
                            ownerAvatarUrl = "",
                            description = null,
                            language = "Kotlin",
                            htmlUrl = "https://github.com/acme/rolling",
                            latestReleaseTag = "nightly",
                        ),
                )
                val saved = assertNotNull(savedApp)
                assertEquals("1.2.3", saved.installedVersion)
                assertEquals("nightly", saved.latestVersion)
                assertFalse(saved.isUpdateAvailable)
                assertNull(saved.installedReleaseId)
                assertNull(saved.installedAssetId)
                assertNull(saved.installedAssetDigest)
                assertEquals(9_999L, saved.boundAt)
            } finally {
                fixture.close()
            }
        }

    private class Fixture(
        val repo: AppsRepositoryImpl,
        private val closeFn: suspend () -> Unit,
    ) {
        suspend fun close() = closeFn()
    }

    private fun createRepository(
        onSaveApp: (InstalledApp) -> Unit = {},
        onPackageInfo: suspend (String) -> SystemPackageInfo?,
    ): Fixture {
        val (clientProvider, backendClient, forgejoRegistry) = createNetworkClients()
        val installedAppsRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAllInstalledApps" -> {
                        flowOf(emptyList<InstalledApp>())
                    }

                    "saveInstalledApp" -> {
                        (args?.firstOrNull() as? InstalledApp)?.let(onSaveApp)
                        Unit
                    }

                    else -> {
                        null
                    }
                }
            } as InstalledAppsRepository
        val appLauncher = proxyOf<AppLauncher> { false }
        val tweaksRepo =
            proxyOf<TweaksRepository> { name ->
                when (name) {
                    "getIncludePreReleases" -> flowOf(false)
                    "getCustomForgeHosts" -> flowOf(emptySet<String>())
                    else -> emptyFlow<Any>()
                }
            }
        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = false

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = onPackageInfo(packageName)

                override suspend fun getAllInstalledPackageNames(): Set<String> = emptySet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = true
            }
        val repo =
            AppsRepositoryImpl(
                appLauncher = appLauncher,
                appsRepository = installedAppsRepo,
                logger = NoOpLogger,
                clientProvider = clientProvider,
                backendApiClient = backendClient,
                packageMonitor = packageMonitor,
                tweaksRepository = tweaksRepo,
                forgejoClientRegistry = forgejoRegistry,
                releaseObservationPort = StubReleaseObservationPort,
                gateway = null,
            )
        return Fixture(repo) {
            clientProvider.close()
            backendClient.close()
            forgejoRegistry.close()
        }
    }

    private fun createNetworkClients(): Triple<GitHubClientProvider, BackendApiClient, ForgejoClientRegistry> {
        val tokenStore =
            object : TokenStore {
                override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

                override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

                override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

                override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

                override suspend fun clear() = Unit

                override suspend fun isTokenExpired(): Boolean = false
            }
        val hostTokenRepo =
            object : HostTokenRepository {
                override fun observeAll(): Flow<List<HostToken>> = MutableStateFlow(emptyList())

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
                ): Result<TokenValidation> = Result.failure(UnsupportedOperationException())
            }
        val clientProvider =
            GitHubClientProvider(
                tokenStore = tokenStore,
                rateLimitRepository =
                    object : RateLimitRepository {
                        override val rateLimitState = MutableStateFlow<RateLimitInfo?>(null)
                        override val rateLimitExhaustedEvent = MutableSharedFlow<RateLimitInfo>()

                        override fun updateRateLimit(
                            rateLimitInfo: RateLimitInfo?,
                            notifyExhausted: Boolean,
                        ) = Unit

                        override fun getCurrentRateLimit(): RateLimitInfo? = null

                        override fun isCurrentlyLimited(): Boolean = false

                        override fun clear() = Unit
                    },
                userSessionRepository =
                    object : UserSessionRepository {
                        override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(false)

                        override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                        override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

                        override val lastKnownSession: SessionSnapshot? = null

                        override suspend fun primeSession() = Unit

                        override fun clearLastKnownSession() = Unit

                        override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                        override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                        override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                        override suspend fun logout() = Unit
                    },
                hostTokenRepository = hostTokenRepo,
                proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
            )
        return Triple(
            clientProvider,
            BackendApiClient(MutableStateFlow(ProxyConfig.None), tokenStore),
            ForgejoClientRegistry(MutableStateFlow(ProxyConfig.None), hostTokenRepo),
        )
    }

    private inline fun <reified T : Any> proxyOf(crossinline handler: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            handler(method.name)
        } as T

    private object NoOpLogger : KomiStoreLogger {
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

    private object StubReleaseObservationPort : ReleaseObservationPort {
        override suspend fun fetchWindow(
            target: RepoObservationTarget,
            options: ObservationFetchOptions,
        ): ObservationFetchOutcome = ObservationFetchOutcome.Skipped

        override fun admitMemoryReleases(
            releases: List<GithubRelease>,
            sourceProfile: SourceContractProfile,
            observedAtMonotonicMs: Long,
        ): ObservationBatch? = null
    }
}
