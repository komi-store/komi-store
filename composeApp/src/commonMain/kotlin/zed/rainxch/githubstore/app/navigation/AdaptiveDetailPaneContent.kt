package zed.rainxch.githubstore.app.navigation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavHostController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.presentation.components.adaptive.AdaptiveDetailArgs
import zed.rainxch.core.presentation.components.adaptive.PlatformPredictiveBackHandler
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.locals.ProvideSceneTicket
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.details.presentation.DetailsRoot
import zed.rainxch.details.presentation.DetailsViewModel
import zed.rainxch.details.presentation.about.AboutRoot
import zed.rainxch.details.presentation.about.DetailsAboutViewModel
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewViewModel
import zed.rainxch.details.presentation.whatsnew.WhatsNewRoot
import kotlin.random.Random

private sealed interface DetailPaneRoute {
    data object Main : DetailPaneRoute

    data class About(
        val repositoryId: Long,
        val owner: String,
        val repo: String,
        val sourceHost: String?,
        val translateTo: String? = null,
        // Keeps AnimatedContent from giving a new opening the saved state of the previous one, which
        // would make the page skip the translation it was opened for.
        val openingId: Long = Random.nextLong(),
    ) : DetailPaneRoute

    data class WhatsNew(
        val repositoryId: Long,
        val owner: String,
        val repo: String,
        val sourceHost: String?,
    ) : DetailPaneRoute
}

private val DetailPaneRouteSaver =
    listSaver<DetailPaneRoute, Any?>(
        save = { route ->
            when (route) {
                DetailPaneRoute.Main -> {
                    listOf("main")
                }

                is DetailPaneRoute.About -> {
                    listOf(
                        "about",
                        route.repositoryId,
                        route.owner,
                        route.repo,
                        route.sourceHost,
                        route.translateTo,
                        route.openingId,
                    )
                }

                is DetailPaneRoute.WhatsNew -> {
                    listOf("whatsnew", route.repositoryId, route.owner, route.repo, route.sourceHost)
                }
            }
        },
        restore = { saved ->
            when (saved.firstOrNull()) {
                "about" -> {
                    DetailPaneRoute.About(
                        repositoryId = (saved.getOrNull(1) as? Long) ?: -1L,
                        owner = (saved.getOrNull(2) as? String).orEmpty(),
                        repo = (saved.getOrNull(3) as? String).orEmpty(),
                        sourceHost = saved.getOrNull(4) as? String,
                        translateTo = saved.getOrNull(5) as? String,
                        openingId = (saved.getOrNull(6) as? Long) ?: Random.nextLong(),
                    )
                }

                "whatsnew" -> {
                    DetailPaneRoute.WhatsNew(
                        repositoryId = (saved.getOrNull(1) as? Long) ?: -1L,
                        owner = (saved.getOrNull(2) as? String).orEmpty(),
                        repo = (saved.getOrNull(3) as? String).orEmpty(),
                        sourceHost = saved.getOrNull(4) as? String,
                    )
                }

                else -> {
                    DetailPaneRoute.Main
                }
            }
        },
    )

private class PaneViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
}

@Composable
fun AdaptiveDetailPaneContent(
    args: AdaptiveDetailArgs,
    navController: NavHostController,
    onCrossNavToRepo: (AdaptiveDetailArgs) -> Unit,
    onClearPane: () -> Unit,
) {
    val vmKey =
        buildString {
            append(args.repositoryId)
            append('|')
            append(args.owner.orEmpty())
            append('|')
            append(args.repo.orEmpty())
            append('|')
            append(args.sourceHost.orEmpty())
            append('|')
            append(args.packageName.orEmpty())
        }
    key(vmKey) {
        val paneOwner = remember(vmKey) { PaneViewModelStoreOwner() }
        DisposableEffect(paneOwner) {
            onDispose {
                paneOwner.viewModelStore.clear()
            }
        }
        CompositionLocalProvider(LocalViewModelStoreOwner provides paneOwner) {
            AdaptiveDetailPaneBody(
                args = args,
                navController = navController,
                onCrossNavToRepo = onCrossNavToRepo,
                onClearPane = onClearPane,
            )
        }
    }
}

@Composable
private fun AdaptiveDetailPaneBody(
    args: AdaptiveDetailArgs,
    navController: NavHostController,
    onCrossNavToRepo: (AdaptiveDetailArgs) -> Unit,
    onClearPane: () -> Unit,
) {
    var route: DetailPaneRoute by rememberSaveable(args, stateSaver = DetailPaneRouteSaver) {
        mutableStateOf(DetailPaneRoute.Main)
    }

    val pageState = remember { SeekableTransitionState(route) }
    LaunchedEffect(route) { pageState.animateTo(route) }

    PlatformPredictiveBackHandler(enabled = route !is DetailPaneRoute.Main) { progress ->
        val page = route
        try {
            progress.collect { fraction ->
                // A page that is still sliding in can't follow the finger yet.
                if (pageState.currentState == page) pageState.seekTo(fraction, DetailPaneRoute.Main)
            }
            route = DetailPaneRoute.Main
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { pageState.snapTo(page) }
            throw ce
        }
    }

    val motion = LocalPersonality.current.motion
    rememberTransition(pageState, label = "detail-pane-route").AnimatedContent(
        transitionSpec = {
            val forward = targetState !is DetailPaneRoute.Main
            if (forward) {
                slideInHorizontally(
                    initialOffsetX = { fullWidth -> fullWidth },
                    animationSpec = motion.medium(),
                ) togetherWith
                    slideOutHorizontally(
                        targetOffsetX = { fullWidth -> -fullWidth / 4 },
                        animationSpec = motion.medium(),
                    )
            } else {
                ContentTransform(
                    targetContentEnter =
                        slideInHorizontally(
                            initialOffsetX = { fullWidth -> -fullWidth / 4 },
                            animationSpec = motion.medium(),
                        ),
                    initialContentExit =
                        slideOutHorizontally(
                            targetOffsetX = { fullWidth -> fullWidth },
                            animationSpec = motion.medium(),
                        ),
                    // Below the leaving page, so that a back swipe uncovers it.
                    targetContentZIndex = -1f,
                )
            }
        },
    ) { current ->
        when (current) {
            DetailPaneRoute.Main -> {
                MainDetailPane(
                    args = args,
                    isCurrentPage = route is DetailPaneRoute.Main,
                    navController = navController,
                    onCrossNavToRepo = onCrossNavToRepo,
                    onClearPane = onClearPane,
                    onOpenAbout = { repoId, owner, repo, sourceHost, translateTo ->
                        route = DetailPaneRoute.About(repoId, owner, repo, sourceHost, translateTo)
                    },
                    onOpenWhatsNew = { repoId, owner, repo, sourceHost ->
                        route = DetailPaneRoute.WhatsNew(repoId, owner, repo, sourceHost)
                    },
                )
            }

            is DetailPaneRoute.About -> {
                val routeArgs =
                    GithubStoreGraph.DetailsAboutScreen(
                        repositoryId = current.repositoryId,
                        owner = current.owner,
                        repo = current.repo,
                        sourceHost = current.sourceHost,
                        translateTo = current.translateTo,
                    )
                val aboutKey =
                    "about|${current.repositoryId}|${current.owner}|${current.repo}|${current.sourceHost.orEmpty()}|${current.openingId}"
                val aboutViewModel: DetailsAboutViewModel =
                    koinViewModel(key = aboutKey) {
                        parametersOf(routeArgs)
                    }
                val sceneRegistry: SceneRegistry = koinInject()
                ProvideSceneTicket(
                    sceneRegistry = sceneRegistry,
                    ticket = aboutViewModel.sceneTicket,
                    onEnter = { aboutViewModel.onSceneEntered() },
                    onCancel = { aboutViewModel.cancelExclusiveReads() },
                    closeOnDispose = true,
                ) {
                    AboutRoot(
                        repositoryId = current.repositoryId,
                        owner = current.owner,
                        repo = current.repo,
                        sourceHost = current.sourceHost,
                        translateTo = current.translateTo,
                        onNavigateBack = { route = DetailPaneRoute.Main },
                        onNavigateToMarkdownViewer = { url ->
                            navController.navigate(GithubStoreGraph.MarkdownViewerScreen(url))
                        },
                        viewModel = aboutViewModel,
                    )
                }
            }

            is DetailPaneRoute.WhatsNew -> {
                val routeArgs =
                    GithubStoreGraph.DetailsWhatsNewScreen(
                        repositoryId = current.repositoryId,
                        owner = current.owner,
                        repo = current.repo,
                        sourceHost = current.sourceHost,
                    )
                val whatsNewKey =
                    "whatsnew|${current.repositoryId}|${current.owner}|${current.repo}|${current.sourceHost.orEmpty()}"
                val whatsNewViewModel: DetailsWhatsNewViewModel =
                    koinViewModel(key = whatsNewKey) {
                        parametersOf(routeArgs)
                    }
                val sceneRegistry: SceneRegistry = koinInject()
                ProvideSceneTicket(
                    sceneRegistry = sceneRegistry,
                    ticket = whatsNewViewModel.sceneTicket,
                    onEnter = { whatsNewViewModel.onSceneEntered() },
                    onCancel = { whatsNewViewModel.cancelExclusiveReads() },
                    closeOnDispose = true,
                ) {
                    WhatsNewRoot(
                        repositoryId = current.repositoryId,
                        owner = current.owner,
                        repo = current.repo,
                        sourceHost = current.sourceHost,
                        onNavigateBack = { route = DetailPaneRoute.Main },
                        viewModel = whatsNewViewModel,
                    )
                }
            }
        }
    }
}

@Composable
private fun MainDetailPane(
    args: AdaptiveDetailArgs,
    isCurrentPage: Boolean,
    navController: NavHostController,
    onCrossNavToRepo: (AdaptiveDetailArgs) -> Unit,
    onClearPane: () -> Unit,
    onOpenAbout: (Long, String, String, String?, String?) -> Unit,
    onOpenWhatsNew: (Long, String, String, String?) -> Unit,
) {
    val vmKey =
        buildString {
            append(args.repositoryId)
            append('|')
            append(args.owner.orEmpty())
            append('|')
            append(args.repo.orEmpty())
            append('|')
            append(args.sourceHost.orEmpty())
            append('|')
            append(args.packageName.orEmpty())
        }
    val routeArgs =
        GithubStoreGraph.DetailsScreen(
            repositoryId = args.repositoryId,
            owner = args.owner.orEmpty(),
            repo = args.repo.orEmpty(),
            isComingFromUpdate = args.isComingFromUpdate,
            sourceHost = args.sourceHost,
            packageName = args.packageName,
        )
    val viewModel: DetailsViewModel =
        koinViewModel(key = vmKey) {
            parametersOf(routeArgs)
        }
    val sceneRegistry: SceneRegistry = koinInject()
    ProvideSceneTicket(
        // Shown behind a back swipe it must not take the network from the page on top: the swipe can still be called off.
        sceneRegistry = sceneRegistry.takeIf { isCurrentPage },
        ticket = viewModel.sceneTicket,
        onEnter = { if (isCurrentPage) viewModel.onSceneEntered() },
        onCancel = { viewModel.cancelExclusiveReads() },
        closeOnDispose = true,
    ) {
        DetailsRoot(
            onNavigateBack = onClearPane,
            onOpenRepositoryInApp = { repoId ->
                onCrossNavToRepo(AdaptiveDetailArgs(repositoryId = repoId))
            },
            onNavigateToDeveloperProfile = { username ->
                navController.navigate(
                    GithubStoreGraph.DeveloperProfileScreen(username = username),
                )
            },
            onNavigateToAbout = onOpenAbout,
            onNavigateToWhatsNew = onOpenWhatsNew,
            onNavigateToIssues = { owner, repo ->
                navController.navigate(GithubStoreGraph.RepoIssuesScreen(owner = owner, repo = repo))
            },
            onNavigateToSecurity = { owner, repo ->
                navController.navigate(GithubStoreGraph.RepoSecurityScreen(owner = owner, repo = repo))
            },
            onNavigateToMarkdownViewer = { url ->
                navController.navigate(GithubStoreGraph.MarkdownViewerScreen(url))
            },
            onNavigateToReviews = { owner, repo, sourceHost, openComposer, composerRating, version, appLabel ->
                navController.navigate(
                    GithubStoreGraph.ReviewsScreen(
                        owner = owner,
                        repo = repo,
                        sourceHost = sourceHost,
                        openComposer = openComposer,
                        composerRating = composerRating,
                        version = version,
                        appLabel = appLabel,
                    ),
                )
            },
            onNavigateToAuthentication = {
                navController.navigate(GithubStoreGraph.AuthenticationScreen)
            },
            onOpenRoutingSettings = {
                navController.navigate(GithubStoreGraph.MirrorPickerScreen)
            },
            viewModel = viewModel,
        )
    }
}
