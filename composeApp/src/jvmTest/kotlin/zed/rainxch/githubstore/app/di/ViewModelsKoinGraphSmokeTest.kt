package zed.rainxch.githubstore.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.toRoute
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import zed.rainxch.apps.data.di.appsModule
import zed.rainxch.apps.presentation.AppsViewModel
import zed.rainxch.auth.data.di.authModule
import zed.rainxch.core.data.di.coreModule
import zed.rainxch.core.data.di.corePlatformModule
import zed.rainxch.core.data.di.databaseModule
import zed.rainxch.core.data.di.networkModule
import zed.rainxch.core.data.diagnostics.JvmDiagnosticSink
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.CoilHttpClientProvider
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.repository.DescriptionTranslator
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.details.data.di.detailsModule
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.presentation.DetailsViewModel
import zed.rainxch.details.presentation.about.DetailsAboutViewModel
import zed.rainxch.details.presentation.markdownviewer.MarkdownViewerViewModel
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewViewModel
import zed.rainxch.devprofile.data.di.devProfileModule
import zed.rainxch.devprofile.presentation.DeveloperProfileViewModel
import zed.rainxch.feed.data.di.feedModule
import zed.rainxch.home.data.di.homeModule
import zed.rainxch.home.presentation.categorylist.CategoryListViewModel
import zed.rainxch.repopages.data.di.repoPagesModule
import zed.rainxch.repopages.presentation.issuedetail.IssueDetailViewModel
import zed.rainxch.repopages.presentation.issues.IssuesViewModel
import zed.rainxch.repopages.presentation.pulls.PullsViewModel
import zed.rainxch.repopages.presentation.security.SecurityViewModel
import zed.rainxch.reviews.presentation.ReviewsViewModel
import zed.rainxch.search.data.di.searchModule
import zed.rainxch.search.presentation.SearchViewModel
import zed.rainxch.tweaks.presentation.TweaksViewModel
import zed.rainxch.tweaks.presentation.hosttokens.HostTokensViewModel
import zed.rainxch.tweaks.presentation.mirror.MirrorPickerViewModel
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ViewModelsKoinGraphSmokeTest {
    @Test
    fun all_eleven_migrated_viewmodels_instantiate_from_production_koin_graph() {
        val tempDir = createTempDirectory("komi-vm-koin-smoke").toFile()
        val resources = SmokeTestResources(tempDir)
        var app: KoinApplication? = null
        var koinScope: CoroutineScope? = null
        try {
            app =
                koinApplication(createEagerInstances = false) {
                    modules(
                        mainModule,
                        corePlatformModule,
                        coreModule,
                        networkModule,
                        databaseModule,
                        viewModelsModule,
                        whatsNewModule,
                        appsModule,
                        authModule,
                        detailsModule,
                        devProfileModule,
                        homeModule,
                        feedModule,
                        repoPagesModule,
                        searchModule,
                        smokeTestOverrides(resources),
                    )
                }
            koinScope = app.koin.get<CoroutineScope>()
            verifyAllElevenViewModels(app.koin, resources)
            verifyDetailViewModels(app.koin)
        } finally {
            resources.close(koinScope, app)
            tempDir.deleteRecursively()
        }
    }

    private fun verifyAllElevenViewModels(
        koin: Koin,
        resources: SmokeTestResources,
    ) {
        // Parameterless ViewModels migrated to viewModelOf (plus HostTokensViewModel with LocalNetworkAccessGate)
        assertNotNull(koin.get<LocalNetworkAccessGate>())
        assertNotNull(koin.get<AppsViewModel>())
        assertNotNull(koin.get<TweaksViewModel>())
        assertNotNull(koin.get<HostTokensViewModel>())
        assertNotNull(koin.get<MirrorPickerViewModel>())

        // 8 pure single-pane NavHost route ViewModels migrated to SavedStateHandle.toRoute + viewModelOf
        val categoryHandle = SavedStateHandle(mapOf("category" to "TRENDING"))
        assertNotNull(koin.get<CategoryListViewModel> { parametersOf(categoryHandle) })

        val reviewsHandle =
            SavedStateHandle(
                mapOf(
                    "owner" to "acme",
                    "repo" to "komi",
                    "sourceHost" to "codeberg.org",
                    "openComposer" to true,
                    "composerRating" to 5,
                    "version" to "1.2.3",
                    "appLabel" to "Komi",
                ),
            )
        assertNotNull(koin.get<ReviewsViewModel> { parametersOf(reviewsHandle) })

        val repoHandle = SavedStateHandle(mapOf("owner" to "acme", "repo" to "komi"))
        assertNotNull(koin.get<IssuesViewModel> { parametersOf(repoHandle) })
        assertNotNull(koin.get<SecurityViewModel> { parametersOf(repoHandle) })
        assertNotNull(koin.get<PullsViewModel> { parametersOf(repoHandle) })

        val issueDetailHandle =
            SavedStateHandle(mapOf("owner" to "acme", "repo" to "komi", "issueNumber" to 42))
        assertNotNull(koin.get<IssueDetailViewModel> { parametersOf(issueDetailHandle) })

        val markdownUrl = "https://raw.githubusercontent.com/a/b/main/docs/c%20d.md?raw=1#sec-2"
        val mdVm = koin.get<MarkdownViewerViewModel> { parametersOf(SavedStateHandle(mapOf("url" to markdownUrl))) }
        assertEquals(markdownUrl, mdVm.state.value.url)

        val devProfileHandle = SavedStateHandle(mapOf("username" to "octocat"))
        assertNotNull(koin.get<DeveloperProfileViewModel> { parametersOf(devProfileHandle) })

        val searchVm = koin.get<SearchViewModel> { parametersOf(null, "Komi") }
        assertEquals("Komi", searchVm.state.value.query)

        resources.githubClientProvider = koin.getOrNull()
        resources.backendApiClient = koin.getOrNull()
        resources.forgejoClientRegistry = koin.getOrNull()
        resources.coilHttpClientProvider = koin.getOrNull()
        resources.discoveryAuxClientProvider = koin.getOrNull()
    }

    private fun verifyDetailViewModels(koin: Koin) {
        assertNotNull(koin.get<DescriptionTranslator>())
        assertNotNull(koin.get<TranslationRepository>())
        // 3 detail pane ViewModels migrated from params[0..5] to typed route objects
        val detailsArgs =
            GithubStoreGraph.DetailsScreen(
                repositoryId = 42L,
                owner = "acme",
                repo = "komi",
                isComingFromUpdate = false,
                sourceHost = null,
                packageName = "com.acme.komi",
            )
        assertNotNull(koin.get<DetailsViewModel> { parametersOf(detailsArgs) })

        val aboutArgs =
            GithubStoreGraph.DetailsAboutScreen(
                repositoryId = 42L,
                owner = "acme",
                repo = "komi",
                sourceHost = null,
            )
        assertNotNull(koin.get<DetailsAboutViewModel> { parametersOf(aboutArgs) })

        val whatsNewArgs =
            GithubStoreGraph.DetailsWhatsNewScreen(
                repositoryId = 42L,
                owner = "acme",
                repo = "komi",
                sourceHost = null,
            )
        assertNotNull(koin.get<DetailsWhatsNewViewModel> { parametersOf(whatsNewArgs) })
    }

    @Test
    fun saved_state_handle_to_route_preserves_seven_review_args_and_complex_markdown_url() {
        val reviewsHandle =
            SavedStateHandle(
                mapOf(
                    "owner" to "org-name",
                    "repo" to "app-name",
                    "sourceHost" to "gitea.example.org",
                    "openComposer" to true,
                    "composerRating" to 4,
                    "version" to "2.5.0-beta.1",
                    "appLabel" to "Komi Store",
                ),
            )
        val reviewsRoute = reviewsHandle.toRoute<GithubStoreGraph.ReviewsScreen>()
        assertEquals(
            GithubStoreGraph.ReviewsScreen(
                owner = "org-name",
                repo = "app-name",
                sourceHost = "gitea.example.org",
                openComposer = true,
                composerRating = 4,
                version = "2.5.0-beta.1",
                appLabel = "Komi Store",
            ),
            reviewsRoute,
        )

        val complexUrl = "https://raw.githubusercontent.com/a/b/main/docs/c%20d.md?raw=1#sec-2"
        val mdHandle = SavedStateHandle(mapOf("url" to complexUrl))
        val mdRoute = mdHandle.toRoute<GithubStoreGraph.MarkdownViewerScreen>()
        assertEquals(complexUrl, mdRoute.url)
    }

    @Test
    fun view_models_module_has_zero_indexed_params_lookups() {
        val moduleFile = File("src/commonMain/kotlin/zed/rainxch/githubstore/app/di/ViewModelsModule.kt")
        assertTrue(moduleFile.exists(), "ViewModelsModule.kt not found at ${moduleFile.absolutePath}")
        val source = moduleFile.readText()
        assertFalse(source.contains("params["), "ViewModelsModule.kt must not contain indexed params[ lookups")
    }
}

private fun smokeTestOverrides(resources: SmokeTestResources): Module =
    module {
        single<JvmDiagnosticSink> { resources.diagnosticSink }
        single<AppDatabase> { resources.database }
        single<DataStore<Preferences>> { resources.baseDataStore }
        single<DataStore<Preferences>>(qualifier = named("announcements")) { resources.announcementsDataStore }
        single<KSafe>(qualifier = named("tokens")) { resources.tokensKsafe }
        single<KSafe>(qualifier = named("prefs")) { resources.prefsKsafe }
        single<KSafe>(qualifier = named("announcements_cache")) { resources.announcementsKsafe }
    }

private class SmokeTestResources(
    tempDir: File,
) {
    private val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: AppDatabase =
        Room
            .databaseBuilder<AppDatabase>(name = File(tempDir, "github_store.db").absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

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
