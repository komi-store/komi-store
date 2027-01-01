package zed.rainxch.core.data.di

import org.koin.core.module.Module
import org.koin.core.qualifier.named
import zed.rainxch.core.data.download.AtomicFileFinalizer
import zed.rainxch.core.data.download.CustomFolderDownloads
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.network.CoilHttpClientProvider
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.InstalledAppsRepositoryImpl
import zed.rainxch.core.data.repository.InstalledAppsWindowCheckRunner
import zed.rainxch.core.data.scheduling.ChannelGate
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.DefaultSceneRegistry
import zed.rainxch.core.data.scheduling.EgressCooldownSource
import zed.rainxch.core.data.scheduling.GatewayAuthFreezeController
import zed.rainxch.core.data.scheduling.GatewayNetworkGenerationBridge
import zed.rainxch.core.data.scheduling.GatewayWindowFetcher
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.PackageTarget
import zed.rainxch.core.data.scheduling.TokenFreeChannelProber
import zed.rainxch.core.data.scheduling.UpdateEgress
import zed.rainxch.core.data.scheduling.UpdateTasksImpl
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.update.LocalProbePort
import zed.rainxch.core.data.update.SourceObservationIngress
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.AuthFreezeController
import zed.rainxch.core.domain.scheduling.GatewayStatusObserver
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.update.ReleaseObservationPort

private fun Module.registerSchedulingProber() {
    single<ChannelGate.Prober> {
        TokenFreeChannelProber(
            proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
            appScope = get(),
        )
    }
}

private fun Module.registerNetworkGenerationBridge() {
    single(createdAtStart = true) {
        GatewayNetworkGenerationBridge(
            gateway = get(),
            scope = get(),
            logger = get(),
            tweaksRepository = get(),
        )
    }
}

internal fun Module.registerSchedulingGateway() {
    registerSchedulingProber()
    registerNetworkGenerationBridge()

    single {
        DiscoveryAuxClientProvider(
            proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
            appScope = get(),
        )
    }

    single {
        CredentialGenerationTracker(
            tokenStore = get(),
            hostTokenRepository = get(),
            scope = get(),
        )
    }

    single<EgressCooldownSource> {
        DefaultEgressCooldownSource(
            rateLimitRepository = get(),
            credentialTracker = get(),
            monotonicClock = get(),
            scope = get(),
        )
    }

    single<NetworkGateway> {
        DefaultNetworkGateway(
            cooldownSource = get(),
            monotonicClock = get(),
            reporter = get(),
            scope = get(),
            channelProber = get(),
            connectivityJudge = get(),
            sceneRegistry = get(),
        )
    }

    single<GatewayStatusObserver> {
        get<NetworkGateway>()
    }

    single<AuthFreezeController> {
        GatewayAuthFreezeController(
            gateway = get(),
        )
    }

    single<UpdateWindowFetcher> {
        val clientProvider = get<GitHubClientProvider>()
        GatewayWindowFetcher(
            backendApiClient = get(),
            githubClient = { clientProvider.client },
            forgejoClientRegistry = get(),
            gateway = get(),
            updateEgress = UpdateEgress(get()),
            logger = get(),
            smartOverflowEnabled = true,
        )
    }

    registerSceneAndMediaPolicies()
}

private fun Module.registerSceneAndMediaPolicies() {
    single {
        CoilHttpClientProvider(
            proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DISCOVERY),
            gateway = get(),
            appScope = get(),
        )
    }

    single<SceneRegistry> {
        val clock = get<MonotonicClock>()
        DefaultSceneRegistry(nowMonotonicMs = { clock.nowMs() })
    }

    single {
        WriteSubmissionRunner(
            scope = get(),
        )
    }

    single {
        DownloadFileKeyLock(
            reporter = get(),
        )
    }

    single {
        CustomFolderDownloads(
            ksafe = get(qualifier = named("prefs")),
            fileLocationsProvider = get(),
        )
    }

    single {
        val customFolderDownloads = get<CustomFolderDownloads>()
        AtomicFileFinalizer(
            reporter = get(),
            onFinalized = { file -> customFolderDownloads.add(file) },
        )
    }
}

private fun Module.registerUpdatePorts() {
    single {
        UpdateStore(
            database = get(),
            reporter = get(),
        )
    }

    single {
        SourceObservationIngress(
            windowFetcher = get(),
            gateway = get(),
            monotonicClock = get(),
            appScope = get(),
        )
    }

    single<ReleaseObservationPort> {
        get<SourceObservationIngress>()
    }

    single {
        LocalProbePort(
            packageMonitor = get(),
            digestVerifier = get(),
            logger = get<KomiStoreLogger>().withTag("LocalProbePort"),
        )
    }
}

internal fun Module.registerScheduling() {
    registerSchedulingGateway()
    registerUpdatePorts()

    single {
        InstalledAppsWindowCheckRunner(
            installedAppsDao = get(),
            installer = get(),
            packageMonitor = get(),
            digestVerifier = get(),
            logger = get(),
            windowFetcher = get(),
            updateStore = get(),
            diagnosticReporter = get(),
            gateway = get(),
            historyDao = get(),
            observationIngressOverride = get(),
            localProbePortOverride = get(),
            monotonicClock = get(),
            appScope = get(),
        )
    }

    single<UpdateTasks> {
        val installedAppsDao = get<InstalledAppDao>()
        UpdateTasksImpl(
            scope = get(),
            checker = get<InstalledAppsWindowCheckRunner>(),
            enabledPackages = {
                installedAppsDao
                    .getEnabledUpdateTargets()
                    .map { PackageTarget(it.packageName, it.sourceHost) }
            },
            logger = get<KomiStoreLogger>().withTag("UpdateTasks"),
            monotonicClock = get(),
            gateway = get(),
            reporter = get(),
        )
    }

    single<InstalledAppsRepository> {
        InstalledAppsRepositoryImpl(
            database = get(),
            installedAppsDao = get(),
            historyDao = get(),
            updateStore = get(),
            windowCheckRunner = get(),
            updateTasks = get(),
            logger = get(),
            diagnosticReporter = get(),
            packageMonitor = get(),
        )
    }
}
