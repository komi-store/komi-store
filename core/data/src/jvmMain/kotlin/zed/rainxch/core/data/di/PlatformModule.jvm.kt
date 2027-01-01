package zed.rainxch.core.data.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import org.koin.dsl.module
import zed.rainxch.core.data.diagnostics.DesktopDiagnosticSessionController
import zed.rainxch.core.data.diagnostics.JvmDiagnosticSink
import zed.rainxch.core.data.download.DefaultDownloadTargetResolver
import zed.rainxch.core.data.download.DesktopDownloadStoragePreflight
import zed.rainxch.core.data.download.DownloadStoragePreflight
import zed.rainxch.core.data.local.data_store.createAnnouncementsDataStore
import zed.rainxch.core.data.local.data_store.createDataStore
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.createDatabaseBootstrap
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.ConnectivityJudge
import zed.rainxch.core.data.scheduling.DesktopConnectivityJudge
import zed.rainxch.core.data.scheduling.DesktopMonotonicClock
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.services.DesktopApkInspector
import zed.rainxch.core.data.services.DesktopDownloadArchiveExporter
import zed.rainxch.core.data.services.DesktopDownloadProgressNotifier
import zed.rainxch.core.data.services.DesktopDownloader
import zed.rainxch.core.data.services.DesktopFileLocationsProvider
import zed.rainxch.core.data.services.DesktopInstaller
import zed.rainxch.core.data.services.DesktopInstallerInfoExtractor
import zed.rainxch.core.data.services.DesktopInstallerStatusProvider
import zed.rainxch.core.data.services.DesktopLocalizationManager
import zed.rainxch.core.data.services.DesktopPackageMonitor
import zed.rainxch.core.data.services.DesktopPendingInstallNotifier
import zed.rainxch.core.data.services.DesktopShutdownFlushRegistry
import zed.rainxch.core.data.services.DesktopUpdateScheduleManager
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.data.services.external.DesktopExternalAppScanner
import zed.rainxch.core.data.services.installer.DesktopExternalInstallerRepository
import zed.rainxch.core.data.utils.DesktopAppLauncher
import zed.rainxch.core.data.utils.DesktopBrowserHelper
import zed.rainxch.core.data.utils.DesktopClipboardHelper
import zed.rainxch.core.data.utils.DesktopShareManager
import zed.rainxch.core.domain.diagnostics.DiagnosticManagement
import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.helpers.AppLauncher
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.LocalNetworkAccessResult
import zed.rainxch.core.domain.repository.ExternalInstallerRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DatabaseRecoverySource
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

        single {
            DesktopShutdownFlushRegistry()
        }

        single<DownloadTargetResolver> {
            val files = get<FileLocationsProvider>()
            val tweaks = get<TweaksRepository>()
            DefaultDownloadTargetResolver(
                defaultDirProvider = { files.userDownloadsDir() },
                customDirProvider = { tweaks.getCustomDownloadDirectoryValue() },
                diagnosticReporter = get(),
            )
        }

        single<DownloadArchiveExporter> {
            DesktopDownloadArchiveExporter()
        }

        single<DownloadStoragePreflight> {
            DesktopDownloadStoragePreflight(
                reporter = get(),
            )
        }

        single<Downloader> {
            val tweaksRepository = get<TweaksRepository>()
            DesktopDownloader(
                files = get(),
                tokenStore = get(),
                digestVerifier = get(),
                hostTokenRepository = get(),
                gateway = get(),
                monotonicClock = get(),
                diagnosticReporter = get(),
                fileKeyLock = get(),
                shutdownFlushRegistry = get(),
                targetResolver = get(),
                storagePreflight = get(),
                atomicFileFinalizer = get(),
                proxyConfigFlow = ProxyManager.configFlow(ProxyScope.DOWNLOAD),
                pickedArchivesDir = { tweaksRepository.getDownloadDirectory().first() },
            )
        }

        single<ExternalInstallerRepository> { DesktopExternalInstallerRepository() }

        single<Installer> {
            DesktopInstaller(
                platform = get(),
                installerInfoExtractor = DesktopInstallerInfoExtractor(),
            )
        }

        single<FileLocationsProvider> {
            DesktopFileLocationsProvider(
                platform = get(),
            )
        }

        single<zed.rainxch.core.domain.system.AggressiveOemDetector> {
            zed.rainxch.core.data.services
                .DesktopAggressiveOemDetector()
        }

        single<PackageMonitor> {
            DesktopPackageMonitor()
        }

        single<ApkInspector> {
            DesktopApkInspector()
        }

        single<ExternalAppScanner> {
            DesktopExternalAppScanner()
        }

        single<LocalizationManager> {
            DesktopLocalizationManager()
        }

        single { JvmDiagnosticSink() }

        single {
            DiagnosticRecorder(
                sink = get<JvmDiagnosticSink>(),
                scope = get<CoroutineScope>(),
            )
        }

        single<DiagnosticReporter> { get<DiagnosticRecorder>() }

        single<DiagnosticManagement> { get<DiagnosticRecorder>() }

        single { createDatabaseBootstrap(get()) }

        single<DatabaseRecoverySource> {
            get<DatabaseBootstrap>()
        }

        single<AppDatabase> {
            get<DatabaseBootstrap>().openBlocking()
        }

        single<DataStore<Preferences>> {
            createDataStore()
        }

        single<DataStore<Preferences>>(
            qualifier =
                org.koin.core.qualifier
                    .named("announcements"),
        ) {
            createAnnouncementsDataStore()
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("tokens"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                fileName = "ghs_tokens",
                baseDir =
                    zed.rainxch.core.data.local.DesktopAppDataPaths
                        .ksafeBaseDir(),
            )
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("prefs"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                fileName = "ghs_prefs",
                baseDir =
                    zed.rainxch.core.data.local.DesktopAppDataPaths
                        .ksafeBaseDir(),
            )
        }

        single<eu.anifantakis.lib.ksafe.KSafe>(
            qualifier =
                org.koin.core.qualifier
                    .named("announcements_cache"),
        ) {
            eu.anifantakis.lib.ksafe.KSafe(
                fileName = "ghs_announcements",
                baseDir =
                    zed.rainxch.core.data.local.DesktopAppDataPaths
                        .ksafeBaseDir(),
            )
        }

        single<BrowserHelper> {
            DesktopBrowserHelper()
        }

        single<ClipboardHelper> {
            DesktopClipboardHelper()
        }

        single<AppLauncher> {
            DesktopAppLauncher(
                logger = get(),
                platform = get(),
            )
        }

        single<ShareManager> {
            DesktopShareManager()
        }

        single<DiagnosticSessionController> {
            DesktopDiagnosticSessionController(
                recorder = get(),
                appVersionInfo = get(),
            )
        }

        single<InstallerStatusProvider> {
            DesktopInstallerStatusProvider()
        }

        single<UpdateScheduleManager> {
            DesktopUpdateScheduleManager()
        }

        single<PendingInstallNotifier> {
            DesktopPendingInstallNotifier()
        }

        single<DownloadProgressNotifier> {
            DesktopDownloadProgressNotifier()
        }

        single<MonotonicClock> {
            DesktopMonotonicClock()
        }

        single<ConnectivityJudge> {
            DesktopConnectivityJudge()
        }

        single<LocalNetworkAccessGate> {
            LocalNetworkAccessGate { LocalNetworkAccessResult.Granted }
        }
    }
