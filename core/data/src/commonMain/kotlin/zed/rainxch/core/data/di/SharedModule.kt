package zed.rainxch.core.data.di

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.qualifier.named
import org.koin.dsl.module
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.data_source.impl.DefaultTokenStore
import zed.rainxch.core.data.di.registerScheduling
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.DefaultAssetSourceRefetcher
import zed.rainxch.core.data.download.MultiSourceDownloaderImpl
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.local.db.dao.FavoriteRepoDao
import zed.rainxch.core.data.local.db.dao.HiddenRepoDao
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.SearchHistoryDao
import zed.rainxch.core.data.local.db.dao.SeenRepoDao
import zed.rainxch.core.data.local.db.dao.SigningFingerprintDao
import zed.rainxch.core.data.local.db.dao.StarredRepoDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.logging.KermitLogger
import zed.rainxch.core.data.mirror.MirrorLatencyProbeImpl
import zed.rainxch.core.data.mirror.MirrorRepositoryImpl
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendExternalMatchApi
import zed.rainxch.core.data.network.BackendReviewsApi
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.DiscoveryClientProvider
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ExternalMatchApiSelector
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.network.MockExternalMatchApi
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.network.ProxyTesterImpl
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.network.TranslationModelCatalogImpl
import zed.rainxch.core.data.repository.AnnouncementsCacheStoreImpl
import zed.rainxch.core.data.repository.AnnouncementsRepositoryImpl
import zed.rainxch.core.data.repository.BrowseFilterStoreImpl
import zed.rainxch.core.data.repository.CacheRepositoryImpl
import zed.rainxch.core.data.repository.ExternalImportRepositoryImpl
import zed.rainxch.core.data.repository.FavouritesRepositoryImpl
import zed.rainxch.core.data.repository.HiddenReposRepositoryImpl
import zed.rainxch.core.data.repository.HostTokenRepositoryImpl
import zed.rainxch.core.data.repository.ProxyRepositoryImpl
import zed.rainxch.core.data.repository.RateLimitRepositoryImpl
import zed.rainxch.core.data.repository.ReviewsRepositoryImpl
import zed.rainxch.core.data.repository.SeenReposRepositoryImpl
import zed.rainxch.core.data.repository.StarredRepositoryImpl
import zed.rainxch.core.data.repository.TweaksRepositoryImpl
import zed.rainxch.core.data.repository.UserSessionRepositoryImpl
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.services.BuildKonfigAppVersionInfo
import zed.rainxch.core.data.services.DefaultDownloadOrchestrator
import zed.rainxch.core.data.services.DefaultSystemInstallSerializer
import zed.rainxch.core.domain.getPlatform
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.network.ProxyTester
import zed.rainxch.core.domain.network.TranslationModelCatalog
import zed.rainxch.core.domain.repository.AnnouncementsCacheStore
import zed.rainxch.core.domain.repository.AnnouncementsRepository
import zed.rainxch.core.domain.repository.BrowseFilterStore
import zed.rainxch.core.domain.repository.CacheRepository
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.HiddenReposRepository
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.system.AppVersionInfo
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase

val coreModule =
    module {
        single {
            CoroutineScope(Dispatchers.IO + SupervisorJob())
        }

        single<KomiStoreLogger> {
            KermitLogger
        }

        single<Platform> {
            getPlatform()
        }

        single<UserSessionRepository> {
            UserSessionRepositoryImpl(
                tokenStore = get(),
                cacheManager = get(),
                httpClientProvider = { get<GitHubClientProvider>().client },
                logger = get(),
                gateway = get(),
            )
        }

        single<FavouritesRepository> {
            FavouritesRepositoryImpl(
                favoriteRepoDao = get(),
                installedAppsDao = get(),
            )
        }

        single<ForgejoClientRegistry> {
            ForgejoClientRegistry(
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
                hostTokenRepository = get(),
            )
        }

        single<CacheRepository> {
            CacheRepositoryImpl(
                logger = get(),
                fileLocationsProvider = get(),
                cacheManager = get(),
                installedAppsDao = get(),
                downloadOrchestrator = get(),
                fileKeyLock = get(),
                customFolderDownloads = get(),
                filesInUse = getOrNull(),
                isLibraryTemporary = { get<DatabaseRecoverySource>().isTemporarySession },
            )
        }

        registerScheduling()

        single<StarredRepository> {
            StarredRepositoryImpl(
                installedAppsDao = get(),
                starredRepoDao = get(),
                platform = get(),
                clientProvider = get(),
                backendApiClient = get(),
                gateway = get(),
                tokenStore = get(),
                validationScope = get(),
                ksafe = get(qualifier = named("prefs")),
            )
        }

        single<TweaksRepository> {
            TweaksRepositoryImpl(
                ksafe = get(qualifier = named("prefs")),
                legacyDataStore = get(),
                fileLocationsProvider = get(),
            )
        }

        single<AppVersionInfo> {
            BuildKonfigAppVersionInfo()
        }

        single<AnnouncementsCacheStore> {
            AnnouncementsCacheStoreImpl(
                ksafe = get(qualifier = named("announcements_cache")),
                legacyDataStore = get(qualifier = named("announcements")),
                appScope = get(),
            )
        }

        single<AnnouncementsRepository> {
            AnnouncementsRepositoryImpl(
                backendApiClient = get(),
                tweaksRepository = get(),
                cacheStore = get(),
                localizationManager = get(),
                appVersionInfo = get(),
                gateway = get(),
            )
        }

        single<MirrorApiClient> {
            MirrorApiClient(
                backendApiClient = get(),
            )
        }

        single<MirrorLatencyProbe> {
            MirrorLatencyProbeImpl(
                clientProvider = { get<DiscoveryAuxClientProvider>().client },
                gateway = get(),
            )
        }

        single<MirrorRepository> {
            val repo =
                MirrorRepositoryImpl(
                    ksafe = get(qualifier = named("prefs")),
                    legacyDataStore = get(),
                    apiClient = get(),
                    latencyProbe = get(),
                    appScope = get(),
                    gateway = get(),
                    monotonicClock = get(),
                )
            ProxyManager.bootstrapMirror(
                repository = repo,
                scope = get(),
            )
            repo
        }

        // Cold-start mirror bootstrap: eagerly resolve the repository (local KSafe cache only;
        // no catalog refresh or latency probing) so the collector runs without opening UI.
        single(qualifier = named("mirror-collector-bootstrap"), createdAtStart = true) {
            get<MirrorRepository>()
        }

        single<SeenReposRepository> {
            SeenReposRepositoryImpl(
                seenRepoDao = get(),
            )
        }

        single<BrowseFilterStore> {
            BrowseFilterStoreImpl()
        }

        single<HiddenReposRepository> {
            HiddenReposRepositoryImpl(
                hiddenRepoDao = get(),
            )
        }

        single<ProxyRepository> {
            ProxyRepositoryImpl(
                ksafe = get(qualifier = named("prefs")),
                legacyDataStore = get(),
                logger = get(),
            )
        }

        single<ProxyTester> {
            ProxyTesterImpl(
                localNetworkAccessGate = get(),
            )
        }

        single<SyncInstalledAppsUseCase> {
            SyncInstalledAppsUseCase(
                packageMonitor = get(),
                installedAppsRepository = get(),
                platform = get(),
                logger = get(),
            )
        }

        single<CacheManager> {
            CacheManager(
                cacheDaoProvider = { get() },
                appScope = get(),
            )
        }

        single<BackendApiClient> {
            BackendApiClient(
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
                tokenStore = get(),
            )
        }

        single { BackendExternalMatchApi(get()) }

        single { BackendReviewsApi(get()) }

        single<ReviewsRepository> { ReviewsRepositoryImpl(get(), gateway = get()) }

        single { MockExternalMatchApi() }

        single<ExternalMatchApi> {
            ExternalMatchApiSelector(
                real = get(),
                mock = get(),
                tweaks = get(),
                scope = get(),
            )
        }

        single<ExternalImportRepository> {
            ExternalImportRepositoryImpl(
                scanner = get<ExternalAppScanner>(),
                externalLinkDao = get(),
                installedAppDao = get(),
                signingFingerprintDao = get(),
                ksafe = get(qualifier = named("prefs")),
                legacyDataStore = get(),
                externalMatchApi = get(),
                backendClient = get(),
                forgejoClientRegistry = get(),
                tweaksRepository = get(),
                starredRepository = get(),
                gateway = get(),
                appScope = get(),
                reporter = get(),
            )
        }

        single<MultiSourceDownloader> {
            MultiSourceDownloaderImpl(
                downloader = get(),
                gateway = get(),
                diagnosticReporter = get(),
                mirrorRepository = get(),
            )
        }

        single<AssetSourceRefetcher> {
            DefaultAssetSourceRefetcher(
                clientProvider = get(),
                logger = get(),
                gateway = get(),
                tokenStore = get(),
                backendApiClient = get(),
                forgejoClientRegistry = get(),
            )
        }

        single {
            DefaultDownloadOrchestrator(
                downloader = get(),
                multiSourceDownloader = get(),
                assetSourceRefetcher = get(),
                digestVerifier = get(),
                installer = get(),
                installedAppsRepository = get(),
                pendingInstallNotifier = get(),
                appScope = get(),
                systemInstallSerializer = get(),
                tokenStore = get(),
                targetResolver = getOrNull(),
                packageMonitor = get<PackageMonitor>(),
                diagnosticReporter = get(),
                filesInUse = getOrNull(),
                tweaksRepository = get(),
            )
        }

        single<DownloadOrchestrator> {
            get<DefaultDownloadOrchestrator>()
        }

        single<SystemInstallReconciler> {
            get<DefaultDownloadOrchestrator>()
        }

        single<SystemInstallSerializer> {
            DefaultSystemInstallSerializer()
        }

        single<DigestVerifier> {
            StreamDigestVerifier
        }
    }

val networkModule =
    module {
        single<GitHubClientProvider> {
            GitHubClientProvider(
                tokenStore = get(),
                rateLimitRepository = get(),
                userSessionRepository = get(),
                hostTokenRepository = get(),
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
            )
        }

        single<TranslationClientProvider> {
            TranslationClientProvider(
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.TRANSLATION),
            )
        }

        single<TranslationModelCatalog> {
            TranslationModelCatalogImpl(clientFor = get<TranslationClientProvider>()::clientFor)
        }

        single<TokenStore> {
            DefaultTokenStore(
                ksafe = get(qualifier = named("tokens")),
                legacyDataStore = get(),
            )
        }

        single<RateLimitRepository> {
            RateLimitRepositoryImpl()
        }

        single<HostTokenRepository> {
            HostTokenRepositoryImpl(
                ksafe = get(qualifier = named("tokens")),
                httpClientProvider = { get<DiscoveryAuxClientProvider>().client },
                gatewayProvider = { get<NetworkGateway>() },
            )
        }

        single<DiscoveryClientProvider> {
            DiscoveryClientProvider(
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
            )
        }

        // A factory, because the client changes with the proxy. Singletons take the provider instead.
        factory<HttpClient>(qualifier = named("test")) {
            get<DiscoveryClientProvider>().client
        }
    }

val databaseModule =
    module {
        single<FavoriteRepoDao> {
            get<AppDatabase>().favoriteRepoDao
        }

        single<InstalledAppDao> {
            get<AppDatabase>().installedAppDao
        }

        single<StarredRepoDao> {
            get<AppDatabase>().starredReposDao
        }

        single<UpdateHistoryDao> {
            get<AppDatabase>().updateHistoryDao
        }

        single<CacheDao> {
            get<AppDatabase>().cacheDao
        }

        single<SeenRepoDao> {
            get<AppDatabase>().seenRepoDao
        }

        single<HiddenRepoDao> {
            get<AppDatabase>().hiddenRepoDao
        }

        single<SearchHistoryDao> {
            get<AppDatabase>().searchHistoryDao
        }

        single<ExternalLinkDao> {
            get<AppDatabase>().externalLinkDao
        }

        single<SigningFingerprintDao> {
            get<AppDatabase>().signingFingerprintDao
        }
    }
