package zed.rainxch.core.data.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module
import zed.rainxch.core.data.diagnostics.AndroidDiagnosticSink
import zed.rainxch.core.data.download.AndroidDownloadStoragePreflight
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.data.local.data_store.createAnnouncementsDataStore
import zed.rainxch.core.data.local.data_store.createDataStore
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.createDatabaseBootstrap
import zed.rainxch.core.data.network.AndroidLocalNetworkAccessCoordinator
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.AndroidConnectivityJudge
import zed.rainxch.core.data.scheduling.AndroidMonotonicClock
import zed.rainxch.core.data.scheduling.AndroidNetworkGenerationBridge
import zed.rainxch.core.data.scheduling.ConnectivityJudge
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.services.AndroidApkInspector
import zed.rainxch.core.data.services.AndroidDownloadArchiveExporter
import zed.rainxch.core.data.services.AndroidDownloadProgressNotifier
import zed.rainxch.core.data.services.AndroidDownloader
import zed.rainxch.core.data.services.AndroidFileLocationsProvider
import zed.rainxch.core.data.services.AndroidInstaller
import zed.rainxch.core.data.services.AndroidInstallerInfoExtractor
import zed.rainxch.core.data.services.AndroidLocalizationManager
import zed.rainxch.core.data.services.AndroidPackageMonitor
import zed.rainxch.core.data.services.AndroidPendingInstallNotifier
import zed.rainxch.core.data.services.AndroidUpdateScheduleManager
import zed.rainxch.core.data.services.DownloadForegroundController
import zed.rainxch.core.data.services.DownloadNotificationObserver
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.external.AndroidExternalAppScanner
import zed.rainxch.core.data.services.external.InstallerSourceClassifier
import zed.rainxch.core.data.services.external.ManifestHintExtractor
import zed.rainxch.core.data.services.installer.AndroidInstallerStatusProvider
import zed.rainxch.core.data.services.installer.ExternalInstallerDiscovery
import zed.rainxch.core.data.services.installer.SilentInstallerDispatcher
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.data.utils.AndroidAppLauncher
import zed.rainxch.core.data.utils.AndroidBrowserHelper
import zed.rainxch.core.data.utils.AndroidClipboardHelper
import zed.rainxch.core.data.utils.AndroidShareManager
import zed.rainxch.core.domain.diagnostics.DiagnosticManagement
import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.helpers.AppLauncher
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.repository.ExternalInstallerRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadProgressNotifier
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerStatusProvider
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.UpdateScheduleManager

actual val corePlatformModule =
    module {

        single<DownloadTargetResolver> {
            val files = get<FileLocationsProvider>()
            val tweaks = get<TweaksRepository>()
            DefaultDownloadTargetResolver(
                defaultDirProvider = { files.appDownloadsDir() },
                customDirProvider = { tweaks.getCustomDownloadDirectoryValue() },
                customDirectoryAllowed = { path -> files.isAllowedCustomDownloadDirectory(path) },
                diagnosticReporter = get(),
                internalFallbackActiveProvider = { files.isInternalDownloadFallbackActive() },
            )
        }

        single<DownloadArchiveExporter> {
            AndroidDownloadArchiveExporter(context = androidContext())
        }

        single<DownloadStoragePreflight> {
            AndroidDownloadStoragePreflight(
                context = androidContext(),
                reporter = get(),
            )
        }

        single<Downloader> {
            AndroidDownloader(
                files = get(),
                tokenStore = get(),
                digestVerifier = get(),
                hostTokenRepository = get(),
                gateway = get(),
                monotonicClock = get(),
                diagnosticReporter = get(),
                fileKeyLock = get(),
                targetResolver = get(),
                storagePreflight = get(),
                atomicFileFinalizer = get(),
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DOWNLOAD),
            )
        }

        // Android only: a desktop download stops waiting when the app is closed.
        single {
            FilesInUse(
                ksafe =
                    get(
                        qualifier =
                            org.koin.core.qualifier
                                .named("prefs"),
                    ),
            )
        }

        single {
            AndroidInstaller(
                context = get(),
                installerInfoExtractor = AndroidInstallerInfoExtractor(androidContext()),
            )
        }

        single {
            ShizukuServiceManager(
                context = androidContext(),
            ).also { it.initialize() }
        }

        single {
            DhizukuServiceManager(
                context = androidContext(),
            ).also { it.initialize() }
        }

        single {
            RootServiceManager(
                context = androidContext(),
                scope = get<CoroutineScope>(),
            ).also { it.initialize() }
        }

        single<Installer> {
            SilentInstallerDispatcher(
                androidContext = androidContext(),
                androidInstaller = get<AndroidInstaller>(),
                shizukuServiceManager = get(),
                dhizukuServiceManager = get(),
                rootServiceManager = get(),
                tweaksRepository = get(),
                scope = get<CoroutineScope>(),
            ).also { dispatcher ->
                dispatcher.observeInstallerPreference()
            }
        }

        single<ExternalInstallerRepository> {
            ExternalInstallerDiscovery(androidContext())
        }

        single<InstallerStatusProvider> {
            AndroidInstallerStatusProvider(
                shizukuServiceManager = get(),
                dhizukuServiceManager = get(),
                rootServiceManager = get(),
                scope = get(),
            )
        }

        single<FileLocationsProvider> {
            AndroidFileLocationsProvider(
                context = get(),
                ksafe =
                    get(
                        qualifier =
                            org.koin.core.qualifier
                                .named("prefs"),
                    ),
            )
        }

        single<zed.rainxch.core.domain.system.AggressiveOemDetector> {
            zed.rainxch.core.data.services
                .AndroidAggressiveOemDetector(context = androidContext())
        }

        single<PendingInstallNotifier> {
            AndroidPendingInstallNotifier(context = androidContext())
        }

        single<DownloadProgressNotifier> {
            AndroidDownloadProgressNotifier(context = androidContext())
        }

        single {
            DownloadForegroundController(androidContext())
        }

        single {
            DownloadNotificationObserver(
                orchestrator = get<DownloadOrchestrator>(),
                notifier = get<DownloadProgressNotifier>(),
                foregroundController = get<DownloadForegroundController>(),
            )
        }

        single<PackageMonitor> {
            AndroidPackageMonitor(androidContext())
        }

        single<ApkInspector> {
            AndroidApkInspector(androidContext())
        }

        single { ManifestHintExtractor() }

        single {
            InstallerSourceClassifier(
                packageManager = androidContext().packageManager,
                selfPackageName = androidContext().packageName,
            )
        }

        single<ExternalAppScanner> {
            AndroidExternalAppScanner(
                context = androidContext(),
                manifestHintExtractor = get(),
                installerSourceClassifier = get(),
            )
        }

        single<LocalizationManager> {
            AndroidLocalizationManager()
        }

        single { AndroidDiagnosticSink(androidContext()) }

        single {
            DiagnosticRecorder(
                sink = get<AndroidDiagnosticSink>(),
                scope = get<CoroutineScope>(),
            )
        }

        single<DiagnosticReporter> { get<DiagnosticRecorder>() }

        single<DiagnosticManagement> { get<DiagnosticRecorder>() }

        single { createDatabaseBootstrap(androidContext(), get()) }

        single<DatabaseRecoverySource> {
            get<DatabaseBootstrap>()
        }

        single<AppDatabase> {
            get<DatabaseBootstrap>().openBlocking()
        }

        single<DataStore<Preferences>> {
            createDataStore(androidContext())
        }

        single<DataStore<Preferences>>(
            qualifier =
                org.koin.core.qualifier
                    .named("announcements"),
        ) {
            createAnnouncementsDataStore(androidContext())
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("tokens"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                context = androidContext(),
                fileName = "ghs_tokens",
            )
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("prefs"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                context = androidContext(),
                fileName = "ghs_prefs",
            )
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("announcements_cache"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                context = androidContext(),
                fileName = "ghs_announcements",
            )
        }

        single<BrowserHelper> {
            AndroidBrowserHelper(androidContext())
        }

        single<ClipboardHelper> {
            AndroidClipboardHelper(androidContext())
        }

        single<AppLauncher> {
            AndroidAppLauncher(
                context = androidContext(),
                logger = get(),
            )
        }

        single<ShareManager> {
            AndroidShareManager(
                context = androidContext(),
            )
        }

        single<UpdateScheduleManager> {
            AndroidUpdateScheduleManager(
                context = androidContext(),
            )
        }

        single<MonotonicClock> {
            AndroidMonotonicClock()
        }

        single<ConnectivityJudge> {
            AndroidConnectivityJudge(androidContext())
        }

        single {
            AndroidLocalNetworkAccessCoordinator(androidContext())
        } bind LocalNetworkAccessGate::class

        single(createdAtStart = true) {
            AndroidNetworkGenerationBridge(
                context = androidContext(),
                gateway = get(),
                appScope = get(),
                logger = get(),
            )
        }
    }
