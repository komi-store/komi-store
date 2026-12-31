package zed.rainxch.core.data.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.diagnostics.JvmDiagnosticSink
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.buildDatabase
import zed.rainxch.core.data.local.db.buildTemporaryDatabase
import zed.rainxch.core.data.local.db.compat.DatabaseBootstrap
import zed.rainxch.core.data.local.db.compat.DatabaseConversion
import zed.rainxch.core.data.local.db.compat.DatabaseSalvage
import zed.rainxch.core.data.local.db.compat.DatabaseSchema
import zed.rainxch.core.data.local.db.compat.JvmDatabaseTargetFactory
import zed.rainxch.core.data.local.db.compat.LocalDatabaseFileOperations
import zed.rainxch.core.data.local.db.compat.RecoveryNoticeStore
import zed.rainxch.core.data.local.db.compat.SqliteSchemaInspector
import zed.rainxch.core.data.local.db.compat.SqliteTableCopier
import zed.rainxch.core.data.local.db.compat.openBundledConnection
import zed.rainxch.core.data.local.db.compat.openBundledReadOnlyConnection
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.CoilHttpClientProvider
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.repository.HostTokenRepositoryImpl
import zed.rainxch.core.data.repository.InstalledAppsRepositoryImpl
import zed.rainxch.core.data.repository.InstalledAppsWindowCheckRunner
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.GatewayNetworkGenerationBridge
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.UpdateTasksImpl
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.data.update.LocalProbePort
import zed.rainxch.core.data.update.SourceObservationIngress
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.update.ReleaseObservationPort
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class ProductionKoinGraphSmokeTest {
    @Test
    fun production_modules_start_and_resolve_the_core_scheduling_graph() {
        val tempDir = createTempDirectory("komi-koin-graph-smoke")
        val resources = TestResources(tempDir.toFile())
        var app: KoinApplication? = null
        var koinScope: CoroutineScope? = null
        val savedProxySnapshot = ProxyManager.captureTestSnapshot()
        try {
            runBlocking {
                resources.prefsKsafe.safePut("mirror_preferred_id", "__custom__")
                resources.prefsKsafe.safePut("mirror_custom_template", "https://mirror.example/{url}")
            }
            ProxyManager.setRoutePlan(RoutePlanSnapshot())
            app =
                koinApplication(createEagerInstances = false) {
                    modules(
                        coreModule,
                        networkModule,
                        databaseModule,
                        corePlatformModule,
                        testOverrides(resources),
                    )
                }
            koinScope = app.koin.get<CoroutineScope>()
            app.createEagerInstances()

            val activeTemplate =
                runBlocking {
                    withTimeout(3_000L) {
                        while (ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET).firstOrNull()?.urlTemplate == null) {
                            delay(10L)
                        }
                        ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET).firstOrNull()?.urlTemplate
                    }
                }
            assertEquals("https://mirror.example/{url}", activeTemplate)

            val koin = app.koin
            verifyResolvedGraph(koin, resources)
        } finally {
            resources.close(koinScope, app)
            ProxyManager.restoreTestSnapshot(savedProxySnapshot)
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun verifyResolvedGraph(
        koin: org.koin.core.Koin,
        resources: TestResources,
    ) {
        assertIs<DefaultNetworkGateway>(koin.get<NetworkGateway>())
        koin.get<CredentialGenerationTracker>()
        val hostTokens = assertIs<HostTokenRepositoryImpl>(koin.get<HostTokenRepository>())
        val tokenStore = koin.get<TokenStore>()
        assertIs<UpdateTasksImpl>(koin.get<UpdateTasks>())
        assertIs<InstalledAppsRepositoryImpl>(koin.get<InstalledAppsRepository>())
        assertIs<SourceObservationIngress>(koin.get<ReleaseObservationPort>())
        koin.get<LocalProbePort>()
        koin.get<InstalledAppsWindowCheckRunner>()
        koin.get<GatewayNetworkGenerationBridge>()

        resources.githubClientProvider = koin.get<GitHubClientProvider>()
        resources.backendApiClient = koin.get<BackendApiClient>()
        resources.forgejoClientRegistry = koin.get<ForgejoClientRegistry>()
        resources.coilHttpClientProvider = koin.get<CoilHttpClientProvider>()
        resources.discoveryAuxClientProvider = koin.get<DiscoveryAuxClientProvider>()

        runBlocking {
            assertNull(hostTokens.get("codeberg.org"))
            assertNull(tokenStore.currentToken())
        }
    }
}

private fun testOverrides(resources: TestResources): Module =
    module {
        // Constructing the default JvmDiagnosticSink creates the real app-data directory as a side effect.
        single<JvmDiagnosticSink> { resources.diagnosticSink }
        single<AppDatabase> { resources.database }
        single<DatabaseBootstrap> { resources.databaseBootstrap }
        single<DataStore<Preferences>> { resources.baseDataStore }
        single<DataStore<Preferences>>(qualifier = named("announcements")) { resources.announcementsDataStore }
        single<KSafe>(qualifier = named("tokens")) { resources.tokensKsafe }
        single<KSafe>(qualifier = named("prefs")) { resources.prefsKsafe }
        single<KSafe>(qualifier = named("announcements_cache")) { resources.announcementsKsafe }
    }

private class TestResources(
    tempDir: File,
) {
    private val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bootstrapScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: AppDatabase =
        Room
            .databaseBuilder<AppDatabase>(name = File(tempDir, "github_store.db").absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    val databaseBootstrap: DatabaseBootstrap =
        run {
            val files = LocalDatabaseFileOperations()
            DatabaseBootstrap(
                scope = bootstrapScope,
                databasePath = { File(tempDir, "bootstrap.db").absolutePath },
                conversion =
                    DatabaseConversion(
                        schema = DatabaseSchema.CURRENT,
                        inspector = SqliteSchemaInspector(::openBundledReadOnlyConnection),
                        files = files,
                        backupRoots = { listOf(File(tempDir, "backups").absolutePath) },
                        salvage =
                            DatabaseSalvage(
                                targetFactory = JvmDatabaseTargetFactory(),
                                copier = SqliteTableCopier(::openBundledConnection),
                                files = files,
                            ),
                    ),
                openDatabase = { path -> buildDatabase(File(path)) },
                openTemporary = ::buildTemporaryDatabase,
                notices = RecoveryNoticeStore(files),
            )
        }

    val diagnosticSink = JvmDiagnosticSink(directory = File(tempDir, "diagnostics/v2"))

    val baseDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(tempDir, "prefs.preferences_pb") },
        )

    val announcementsDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(tempDir, "announcements.preferences_pb") },
        )

    val tokensKsafe: KSafe = KSafe(fileName = "ghs_tokens", baseDir = tempDir)
    val prefsKsafe: KSafe = KSafe(fileName = "ghs_prefs", baseDir = tempDir)
    val announcementsKsafe: KSafe = KSafe(fileName = "ghs_announcements", baseDir = tempDir)

    var githubClientProvider: GitHubClientProvider? = null
    var backendApiClient: BackendApiClient? = null
    var forgejoClientRegistry: ForgejoClientRegistry? = null
    var coilHttpClientProvider: CoilHttpClientProvider? = null
    var discoveryAuxClientProvider: DiscoveryAuxClientProvider? = null

    fun close(
        koinScope: CoroutineScope?,
        app: KoinApplication?,
    ) {
        koinScope?.let(::cancelAndJoin)
        database.close()
        githubClientProvider?.close()
        backendApiClient?.close()
        forgejoClientRegistry?.let { registry -> runBlocking { registry.close() } }
        coilHttpClientProvider?.close()
        discoveryAuxClientProvider?.close()
        cancelAndJoin(dataStoreScope)
        cancelAndJoin(bootstrapScope)
        app?.close()
        tokensKsafe.close()
        prefsKsafe.close()
        announcementsKsafe.close()
    }
}

private fun cancelAndJoin(scope: CoroutineScope) {
    scope.cancel()
    runBlocking { scope.coroutineContext.job.join() }
}
