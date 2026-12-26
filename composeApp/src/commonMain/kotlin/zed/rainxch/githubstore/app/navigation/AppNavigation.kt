package zed.rainxch.githubstore.app.navigation

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import zed.rainxch.apps.presentation.AppsRoot
import zed.rainxch.apps.presentation.AppsViewModel
import zed.rainxch.apps.presentation.import.EXTERNAL_IMPORT_OPEN_LINK_SHEET_KEY
import zed.rainxch.apps.presentation.import.ExternalImportRoot
import zed.rainxch.apps.presentation.starred.StarredPickerRoot
import zed.rainxch.apps.presentation.starred.StarredPickerViewModel
import zed.rainxch.auth.presentation.AuthenticationRoot
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.model.appearance.ContentWidth
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.components.adaptive.AdaptiveDetailArgs
import zed.rainxch.core.presentation.components.adaptive.AdaptiveListDetailScaffold
import zed.rainxch.core.presentation.components.adaptive.rememberAdaptiveListDetailState
import zed.rainxch.core.presentation.locals.LocalAnimatedVisibilityScope
import zed.rainxch.core.presentation.locals.LocalContentWidth
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.locals.LocalScrollbarEnabled
import zed.rainxch.core.presentation.locals.LocalSharedTransitionScope
import zed.rainxch.core.presentation.locals.ProvideSceneTicket
import zed.rainxch.details.presentation.DetailsRoot
import zed.rainxch.details.presentation.DetailsViewModel
import zed.rainxch.details.presentation.about.AboutRoot
import zed.rainxch.details.presentation.about.DetailsAboutViewModel
import zed.rainxch.details.presentation.markdownviewer.MarkdownViewerRoot
import zed.rainxch.details.presentation.markdownviewer.MarkdownViewerViewModel
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewViewModel
import zed.rainxch.details.presentation.whatsnew.WhatsNewRoot
import zed.rainxch.devprofile.presentation.DeveloperProfileRoot
import zed.rainxch.favourites.presentation.FavouritesRoot
import zed.rainxch.favourites.presentation.FavouritesViewModel
import zed.rainxch.favourites.presentation.import.ImportStarsRoot
import zed.rainxch.favourites.presentation.import.ImportStarsViewModel
import zed.rainxch.feed.presentation.FeedRoot
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.adaptive_pick_repo_subtitle
import zed.rainxch.githubstore.core.presentation.res.adaptive_pick_repo_title
import zed.rainxch.home.domain.model.HomeCategory
import zed.rainxch.home.presentation.HomeRoot
import zed.rainxch.home.presentation.categorylist.CategoryListRoot
import zed.rainxch.home.presentation.categorylist.CategoryListViewModel
import zed.rainxch.profile.presentation.announcements.AnnouncementsScreen
import zed.rainxch.profile.presentation.announcements.AnnouncementsViewModel
import zed.rainxch.profile.presentation.whatsnew.WhatsNewHistoryScreen
import zed.rainxch.profile.presentation.whatsnew.WhatsNewViewModel
import zed.rainxch.recentlyviewed.presentation.RecentlyViewedRoot
import zed.rainxch.repopages.presentation.issuedetail.IssueDetailRoot
import zed.rainxch.repopages.presentation.issuedetail.IssueDetailViewModel
import zed.rainxch.repopages.presentation.issues.IssuesRoot
import zed.rainxch.repopages.presentation.issues.IssuesViewModel
import zed.rainxch.repopages.presentation.pulls.PullsRoot
import zed.rainxch.repopages.presentation.pulls.PullsViewModel
import zed.rainxch.repopages.presentation.security.SecurityRoot
import zed.rainxch.repopages.presentation.security.SecurityViewModel
import zed.rainxch.reviews.presentation.ReviewsRoot
import zed.rainxch.reviews.presentation.ReviewsViewModel
import zed.rainxch.reviews.presentation.moderation.ModerationRoot
import zed.rainxch.reviews.presentation.moderation.ModerationViewModel
import zed.rainxch.search.presentation.SearchRoot
import zed.rainxch.search.presentation.SearchViewModel
import zed.rainxch.starred.presentation.StarredReposRoot
import zed.rainxch.starred.presentation.StarredReposViewModel
import zed.rainxch.tweaks.presentation.TweaksRoot
import zed.rainxch.tweaks.presentation.appinfo.AppInfoRoot
import zed.rainxch.tweaks.presentation.hidden.HiddenRepositoriesRoot
import zed.rainxch.tweaks.presentation.hosttokens.HostTokensRoot
import zed.rainxch.tweaks.presentation.licenses.LicensesRoot
import zed.rainxch.tweaks.presentation.mirror.MirrorPickerRoot
import zed.rainxch.tweaks.presentation.utils.TweaksDeepLinkBus
import zed.rainxch.tweaks.presentation.skipped.SkippedUpdatesRoot
import zed.rainxch.core.presentation.components.bars.KomiTabCardState
import zed.rainxch.core.presentation.components.bars.LocalTabCardSlot
import zed.rainxch.core.presentation.personality.ClassicPersonality

@Composable
fun AppNavigation(
    navController: NavHostController,
    isScrollbarEnabled: Boolean,
    contentWidth: ContentWidth,
) {
    val appsViewModel = koinViewModel<AppsViewModel>()
    val appsState by appsViewModel.state.collectAsStateWithLifecycle()

    val whatsNewViewModel = koinViewModel<WhatsNewViewModel>()
    val announcementsViewModel = koinViewModel<AnnouncementsViewModel>()
    val announcementsUnreadCount by announcementsViewModel.unreadCount.collectAsStateWithLifecycle()
    val sceneRegistry: SceneRegistry = koinInject()

    CompositionLocalProvider(
        LocalScrollbarEnabled provides isScrollbarEnabled,
        LocalContentWidth provides contentWidth,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val rail = maxWidth < 1140.dp
            Row(modifier = Modifier.fillMaxSize()) {
                val desktopDrawerCurrent =
                    navController
                        .currentBackStackEntryAsState()
                        .value
                        .getCurrentScreen()

                if (isDesktop() && desktopDrawerCurrent != null) {
                    DesktopSidebar(
                        currentScreen = desktopDrawerCurrent,
                        onNavigate = { target ->
                            navController.navigate(target) {
                                popUpTo(GithubStoreGraph.ExploreScreen) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = target != GithubStoreGraph.ExploreScreen
                            }
                        },
                        rail = rail,
                        unreadAnnouncementsCount = announcementsUnreadCount,
                    )
                }

                Box(
                    modifier =
                        if (isDesktop()) {
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        } else {
                            Modifier.fillMaxSize()
                        },
                ) {
                    val density = LocalDensity.current
                    var bottomBarHeight by remember { mutableStateOf(0.dp) }
                    // Classic's tab card, after Chocola; Manga keeps its bottom bar and the desktop
                    // its sidebar.
                    val tabCardState = remember { KomiTabCardState() }
                    val tabCard = tabCardState.takeIf { LocalPersonality.current is ClassicPersonality && !isDesktop() }
                    val currentScreen =
                        navController.currentBackStackEntryAsState().value.getCurrentScreen()
                    val showBottomBar =
                        currentScreen != null &&
                            !isDesktop() &&
                            BottomNavigationUtils
                                .allowedScreens()
                                .any { it.screen::class == currentScreen::class }

                    // Classic's tab screens draw their tab card over their own content.
                    val bottomInset = if (showBottomBar && tabCard == null) bottomBarHeight else 0.dp
                    SharedTransitionLayout(
                        modifier =
                            Modifier
                                .padding(bottom = bottomInset)
                                .consumeWindowInsets(PaddingValues(bottom = bottomInset)),
                    ) {
                        val motion = LocalPersonality.current.motion
                        NavHost(
                            navController = navController,
                            startDestination = GithubStoreGraph.ExploreScreen,
                            modifier = Modifier.background(LocalPersonality.current.colors.background),
                            enterTransition = {
                                val from = initialState.bottomNavIndex()
                                val to = targetState.bottomNavIndex()
                                if (from != null && to != null && from != to) {
                                    val sign = if (to > from) 1 else -1
                                    slideInHorizontally(
                                        initialOffsetX = { it * sign },
                                        animationSpec = motion.medium(),
                                    ) + fadeIn(motion.medium())
                                } else {
                                    slideInHorizontally(
                                        initialOffsetX = { it / 6 },
                                        animationSpec = motion.medium(),
                                    ) + fadeIn(motion.medium())
                                }
                            },
                            exitTransition = {
                                val from = initialState.bottomNavIndex()
                                val to = targetState.bottomNavIndex()
                                if (from != null && to != null && from != to) {
                                    val sign = if (to > from) -1 else 1
                                    slideOutHorizontally(
                                        targetOffsetX = { it * sign },
                                        animationSpec = motion.medium(),
                                    ) + fadeOut(motion.medium())
                                } else {
                                    fadeOut(motion.short())
                                }
                            },
                            popEnterTransition = {
                                fadeIn(motion.medium())
                            },
                            popExitTransition = {
                                slideOutHorizontally(
                                    targetOffsetX = { it / 6 },
                                    animationSpec = motion.medium(),
                                ) + fadeOut(motion.medium())
                            },
                        ) {
                            composable<GithubStoreGraph.ExploreScreen> {
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides this@SharedTransitionLayout,
                                    LocalAnimatedVisibilityScope provides this@composable,
                                    LocalTabCardSlot provides tabCard?.slot(tabIdOf(GithubStoreGraph.ExploreScreen)),
                                ) {
                                    val listDetailState = rememberAdaptiveListDetailState()

                                    AdaptiveListDetailScaffold(
                                        state = listDetailState,
                                        emptyPaneTitle = stringResource(Res.string.adaptive_pick_repo_title),
                                        emptyPaneSubtitle = stringResource(Res.string.adaptive_pick_repo_subtitle),
                                        list = { isExpanded ->
                                            FeedRoot(
                                                onNavigateToDetails = { repoId ->
                                                    if (isExpanded) {
                                                        listDetailState.select(
                                                            AdaptiveDetailArgs(repositoryId = repoId),
                                                        )
                                                    } else {
                                                        navController.navigate(
                                                            GithubStoreGraph.DetailsScreen(
                                                                repositoryId = repoId,
                                                            ),
                                                        )
                                                    }
                                                },
                                                onNavigateToSearch = {
                                                    navController.navigate(GithubStoreGraph.SearchScreen())
                                                },
                                                onNavigateToProfile = {
                                                    navController.navigate(GithubStoreGraph.ProfileGraph.ProfileScreen)
                                                },
                                                onNavigateToAuthentication = {
                                                    navController.navigate(GithubStoreGraph.AuthenticationScreen)
                                                },
                                                onOpenRoutingSettings = {
                                                    navController.navigate(GithubStoreGraph.MirrorPickerScreen)
                                                },
                                            )
                                        },
                                        detail = { args ->
                                            AdaptiveDetailPaneContent(
                                                args = args,
                                                navController = navController,
                                                onCrossNavToRepo = { newArgs ->
                                                    listDetailState.select(
                                                        newArgs,
                                                    )
                                                },
                                                onClearPane = { listDetailState.clear() },
                                            )
                                        },
                                    )
                                }
                            }

                            composable<GithubStoreGraph.ChartsScreen> {
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides this@SharedTransitionLayout,
                                    LocalAnimatedVisibilityScope provides this@composable,
                                    LocalTabCardSlot provides tabCard?.slot(tabIdOf(GithubStoreGraph.ChartsScreen)),
                                ) {
                                    val listDetailState = rememberAdaptiveListDetailState()

                                    AdaptiveListDetailScaffold(
                                        state = listDetailState,
                                        emptyPaneTitle = stringResource(Res.string.adaptive_pick_repo_title),
                                        emptyPaneSubtitle = stringResource(Res.string.adaptive_pick_repo_subtitle),
                                        list = { isExpanded ->
                                            HomeRoot(
                                                onNavigateToSearch = {
                                                    navController.navigate(GithubStoreGraph.SearchScreen())
                                                },
                                                onNavigateToDetails = { repoId ->
                                                    if (isExpanded) {
                                                        listDetailState.select(
                                                            AdaptiveDetailArgs(repositoryId = repoId),
                                                        )
                                                    } else {
                                                        navController.navigate(
                                                            GithubStoreGraph.DetailsScreen(
                                                                repositoryId = repoId,
                                                            ),
                                                        )
                                                    }
                                                },
                                                onNavigateToAuthentication = {
                                                    navController.navigate(
                                                        GithubStoreGraph.AuthenticationScreen,
                                                    )
                                                },
                                                onOpenRoutingSettings = {
                                                    navController.navigate(GithubStoreGraph.MirrorPickerScreen)
                                                },
                                            )
                                        },
                                        detail = { args ->
                                            AdaptiveDetailPaneContent(
                                                args = args,
                                                navController = navController,
                                                onCrossNavToRepo = { newArgs ->
                                                    listDetailState.select(
                                                        newArgs,
                                                    )
                                                },
                                                onClearPane = { listDetailState.clear() },
                                            )
                                        },
                                    )
                                }
                            }

                            composable<GithubStoreGraph.CategoryListScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.CategoryListScreen>()
                                val category =
                                    runCatching {
                                        HomeCategory.valueOf(args.category)
                                    }.getOrDefault(HomeCategory.HOT_RELEASE)
                                val categoryViewModel: CategoryListViewModel =
                                    koinViewModel { parametersOf(category) }
                                ProvideSceneTicket(
                                    sceneRegistry = sceneRegistry,
                                    ticket = categoryViewModel.sceneTicket,
                                ) {
                                    CategoryListRoot(
                                        category = category,
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToDetails = { repoId ->
                                            navController.navigate(
                                                GithubStoreGraph.DetailsScreen(repositoryId = repoId),
                                            )
                                        },
                                        viewModel = categoryViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.SearchScreen> { backStackEntry ->
                                val args = backStackEntry.toRoute<GithubStoreGraph.SearchScreen>()
                                val initialPlatform =
                                    args.initialPlatform?.let { name ->
                                        runCatching {
                                            DiscoveryPlatform.valueOf(name)
                                        }.getOrNull()
                                    }
                                val listDetailState = rememberAdaptiveListDetailState()
                                val pickRepoTitle =
                                    stringResource(Res.string.adaptive_pick_repo_title)
                                val pickRepoSubtitle =
                                    stringResource(Res.string.adaptive_pick_repo_subtitle)
                                val searchViewModel: SearchViewModel =
                                    koinViewModel {
                                        parametersOf(initialPlatform)
                                    }
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides this@SharedTransitionLayout,
                                    LocalAnimatedVisibilityScope provides this@composable,
                                ) {
                                    AdaptiveListDetailScaffold(
                                        state = listDetailState,
                                        emptyPaneTitle = pickRepoTitle,
                                        emptyPaneSubtitle = pickRepoSubtitle,
                                        list = { isExpanded ->
                                            SearchRoot(
                                                onNavigateBack = {
                                                    navController.navigateUp()
                                                },
                                                onNavigateToDetails = { repoId, owner, repo, sourceHost ->
                                                    if (isExpanded) {
                                                        listDetailState.select(
                                                            AdaptiveDetailArgs(
                                                                repositoryId = repoId,
                                                                owner = owner,
                                                                repo = repo,
                                                                sourceHost = sourceHost,
                                                            ),
                                                        )
                                                    } else {
                                                        navController.navigate(
                                                            GithubStoreGraph.DetailsScreen(
                                                                repositoryId = repoId,
                                                                owner = owner,
                                                                repo = repo,
                                                                sourceHost = sourceHost,
                                                            ),
                                                        )
                                                    }
                                                },
                                                onNavigateToDetailsFromLink = { owner, repo ->
                                                    if (isExpanded) {
                                                        listDetailState.select(
                                                            AdaptiveDetailArgs(
                                                                owner = owner,
                                                                repo = repo,
                                                            ),
                                                        )
                                                    } else {
                                                        navController.navigate(
                                                            GithubStoreGraph.DetailsScreen(
                                                                owner = owner,
                                                                repo = repo,
                                                            ),
                                                        )
                                                    }
                                                },
                                                onNavigateToDeveloperProfile = { username ->
                                                    navController.navigate(
                                                        GithubStoreGraph.DeveloperProfileScreen(
                                                            username = username,
                                                        ),
                                                    )
                                                },
                                                onNavigateToAuthentication = {
                                                    navController.navigate(
                                                        GithubStoreGraph.AuthenticationScreen,
                                                    )
                                                },
                                                onOpenRoutingSettings = {
                                                    navController.navigate(GithubStoreGraph.MirrorPickerScreen)
                                                },
                                                viewModel = searchViewModel,
                                            )
                                        },
                                        detail = { detailArgs ->
                                            AdaptiveDetailPaneContent(
                                                args = detailArgs,
                                                navController = navController,
                                                onCrossNavToRepo = { newArgs ->
                                                    listDetailState.select(
                                                        newArgs,
                                                    )
                                                },
                                                onClearPane = { listDetailState.clear() },
                                            )
                                        },
                                    )
                                }
                            }

                            composable<GithubStoreGraph.DetailsScreen> { backStackEntry ->
                                val animatedScope = this
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides this@SharedTransitionLayout,
                                    LocalAnimatedVisibilityScope provides animatedScope,
                                ) {
                                    val args =
                                        backStackEntry.toRoute<GithubStoreGraph.DetailsScreen>()
                                    val detailsViewModel: DetailsViewModel =
                                        koinViewModel {
                                            parametersOf(
                                                args.repositoryId,
                                                args.owner,
                                                args.repo,
                                                args.isComingFromUpdate,
                                                args.sourceHost,
                                                args.packageName,
                                            )
                                        }
                                    ProvideSceneTicket(
                                        sceneRegistry = sceneRegistry,
                                        ticket = detailsViewModel.sceneTicket,
                                        onEnter = { detailsViewModel.onSceneEntered() },
                                        onCancel = { detailsViewModel.cancelExclusiveReads() },
                                        closeOnDispose = false,
                                    ) {
                                        DetailsRoot(
                                            onNavigateBack = {
                                                navController.navigateUp()
                                            },
                                            onOpenRepositoryInApp = { repoId ->
                                                navController.navigate(
                                                    GithubStoreGraph.DetailsScreen(
                                                        repositoryId = repoId,
                                                    ),
                                                )
                                            },
                                            onNavigateToDeveloperProfile = { username ->
                                                navController.navigate(
                                                    GithubStoreGraph.DeveloperProfileScreen(
                                                        username = username,
                                                    ),
                                                )
                                            },
                                            onNavigateToAbout = { repoId, owner, repo, sourceHost, translateTo ->
                                                navController.navigate(
                                                    GithubStoreGraph.DetailsAboutScreen(
                                                        repositoryId = repoId,
                                                        owner = owner,
                                                        repo = repo,
                                                        sourceHost = sourceHost,
                                                        translateTo = translateTo,
                                                    ),
                                                )
                                            },
                                            onNavigateToWhatsNew = { repoId, owner, repo, sourceHost ->
                                                navController.navigate(
                                                    GithubStoreGraph.DetailsWhatsNewScreen(
                                                        repositoryId = repoId,
                                                        owner = owner,
                                                        repo = repo,
                                                        sourceHost = sourceHost,
                                                    ),
                                                )
                                            },
                                            onNavigateToIssues = { owner, repo ->
                                                navController.navigate(
                                                    GithubStoreGraph.RepoIssuesScreen(
                                                        owner = owner,
                                                        repo = repo,
                                                    ),
                                                )
                                            },
                                            onNavigateToSecurity = { owner, repo ->
                                                navController.navigate(
                                                    GithubStoreGraph.RepoSecurityScreen(
                                                        owner = owner,
                                                        repo = repo,
                                                    ),
                                                )
                                            },
                                            onNavigateToReviews = {
                                                owner,
                                                repo,
                                                sourceHost,
                                                openComposer,
                                                composerRating,
                                                version,
                                                appLabel,
                                                ->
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
                                            onNavigateToMarkdownViewer = { url ->
                                                navController.navigate(
                                                    GithubStoreGraph.MarkdownViewerScreen(
                                                        url,
                                                    ),
                                                )
                                            },
                                            onNavigateToAuthentication = {
                                                navController.navigate(
                                                    GithubStoreGraph.AuthenticationScreen,
                                                )
                                            },
                                            onOpenRoutingSettings = {
                                                navController.navigate(GithubStoreGraph.MirrorPickerScreen)
                                            },
                                            viewModel = detailsViewModel,
                                        )
                                    }
                                }
                            }

                            composable<GithubStoreGraph.DetailsAboutScreen>(
                                enterTransition = {
                                    slideInHorizontally(
                                        initialOffsetX = { fullWidth -> fullWidth },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                exitTransition = {
                                    slideOutHorizontally(
                                        targetOffsetX = { fullWidth -> -fullWidth / 4 },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                popEnterTransition = {
                                    slideInHorizontally(
                                        initialOffsetX = { fullWidth -> -fullWidth / 4 },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                popExitTransition = {
                                    slideOutHorizontally(
                                        targetOffsetX = { fullWidth -> fullWidth },
                                        animationSpec = motion.medium(),
                                    )
                                },
                            ) { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.DetailsAboutScreen>()
                                val aboutViewModel: DetailsAboutViewModel =
                                    koinViewModel {
                                        parametersOf(args.repositoryId, args.owner, args.repo, args.sourceHost)
                                    }
                                ProvideSceneTicket(
                                    sceneRegistry = sceneRegistry,
                                    ticket = aboutViewModel.sceneTicket,
                                    onEnter = { aboutViewModel.onSceneEntered() },
                                    onCancel = { aboutViewModel.cancelExclusiveReads() },
                                ) {
                                    AboutRoot(
                                        repositoryId = args.repositoryId,
                                        owner = args.owner,
                                        repo = args.repo,
                                        sourceHost = args.sourceHost,
                                        translateTo = args.translateTo,
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToMarkdownViewer = { url ->
                                            navController.navigate(
                                                GithubStoreGraph.MarkdownViewerScreen(
                                                    url,
                                                ),
                                            )
                                        },
                                        viewModel = aboutViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.DetailsWhatsNewScreen>(
                                enterTransition = {
                                    slideInHorizontally(
                                        initialOffsetX = { fullWidth -> fullWidth },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                exitTransition = {
                                    slideOutHorizontally(
                                        targetOffsetX = { fullWidth -> -fullWidth / 4 },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                popEnterTransition = {
                                    slideInHorizontally(
                                        initialOffsetX = { fullWidth -> -fullWidth / 4 },
                                        animationSpec = motion.medium(),
                                    )
                                },
                                popExitTransition = {
                                    slideOutHorizontally(
                                        targetOffsetX = { fullWidth -> fullWidth },
                                        animationSpec = motion.medium(),
                                    )
                                },
                            ) { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.DetailsWhatsNewScreen>()
                                val whatsNewScreenViewModel: DetailsWhatsNewViewModel =
                                    koinViewModel {
                                        parametersOf(args.repositoryId, args.owner, args.repo, args.sourceHost)
                                    }
                                ProvideSceneTicket(
                                    sceneRegistry = sceneRegistry,
                                    ticket = whatsNewScreenViewModel.sceneTicket,
                                    onEnter = { whatsNewScreenViewModel.onSceneEntered() },
                                    onCancel = { whatsNewScreenViewModel.cancelExclusiveReads() },
                                ) {
                                    WhatsNewRoot(
                                        repositoryId = args.repositoryId,
                                        owner = args.owner,
                                        repo = args.repo,
                                        sourceHost = args.sourceHost,
                                        onNavigateBack = { navController.navigateUp() },
                                        viewModel = whatsNewScreenViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.ReviewsScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.ReviewsScreen>()
                                val reviewsViewModel: ReviewsViewModel =
                                    koinViewModel {
                                        parametersOf(
                                            args.owner,
                                            args.repo,
                                            args.sourceHost,
                                            args.openComposer,
                                            args.composerRating,
                                            args.version,
                                            args.appLabel,
                                        )
                                    }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = reviewsViewModel.sceneTicket) {
                                    ReviewsRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToAuthentication = {
                                            navController.navigate(GithubStoreGraph.AuthenticationScreen)
                                        },
                                        onNavigateToModeration = {
                                            navController.navigate(GithubStoreGraph.ReviewModerationScreen)
                                        },
                                        viewModel = reviewsViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.ReviewModerationScreen> {
                                val moderationViewModel: ModerationViewModel = koinViewModel()
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = moderationViewModel.sceneTicket) {
                                    ModerationRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        onOpenRepo = { repo ->
                                            navController.navigate(
                                                GithubStoreGraph.ReviewsScreen(
                                                    owner = repo.owner,
                                                    repo = repo.name,
                                                    sourceHost = repo.host,
                                                ),
                                            )
                                        },
                                        viewModel = moderationViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.RepoIssuesScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.RepoIssuesScreen>()
                                val issuesViewModel: IssuesViewModel =
                                    koinViewModel { parametersOf(args.owner, args.repo) }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = issuesViewModel.sceneTicket) {
                                    IssuesRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        onOpenIssue = { issueNumber ->
                                            navController.navigate(
                                                GithubStoreGraph.RepoIssueDetailScreen(
                                                    owner = args.owner,
                                                    repo = args.repo,
                                                    issueNumber = issueNumber,
                                                ),
                                            )
                                        },
                                        viewModel = issuesViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.RepoIssueDetailScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.RepoIssueDetailScreen>()
                                val issueDetailViewModel: IssueDetailViewModel =
                                    koinViewModel { parametersOf(args.owner, args.repo, args.issueNumber) }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = issueDetailViewModel.sceneTicket) {
                                    IssueDetailRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        viewModel = issueDetailViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.RepoSecurityScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.RepoSecurityScreen>()
                                val securityViewModel: SecurityViewModel =
                                    koinViewModel { parametersOf(args.owner, args.repo) }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = securityViewModel.sceneTicket) {
                                    SecurityRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        viewModel = securityViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.RepoPullsScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.RepoPullsScreen>()
                                val pullsViewModel: PullsViewModel =
                                    koinViewModel { parametersOf(args.owner, args.repo) }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = pullsViewModel.sceneTicket) {
                                    PullsRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        onOpenPull = { number ->
                                            navController.navigate(
                                                GithubStoreGraph.RepoIssueDetailScreen(
                                                    owner = args.owner,
                                                    repo = args.repo,
                                                    issueNumber = number,
                                                ),
                                            )
                                        },
                                        viewModel = pullsViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.MarkdownViewerScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.MarkdownViewerScreen>()
                                val markdownViewerViewModel: MarkdownViewerViewModel =
                                    koinViewModel { parametersOf(args.url) }
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = markdownViewerViewModel.sceneTicket) {
                                    MarkdownViewerRoot(
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToMarkdownViewer = { url ->
                                            navController.navigate(
                                                GithubStoreGraph.MarkdownViewerScreen(url),
                                            )
                                        },
                                        viewModel = markdownViewerViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.DeveloperProfileScreen> { backStackEntry ->
                                val args =
                                    backStackEntry.toRoute<GithubStoreGraph.DeveloperProfileScreen>()
                                DeveloperProfileRoot(
                                    onNavigateBack = {
                                        navController.navigateUp()
                                    },
                                    onNavigateToDetails = { repoId ->
                                        navController.navigate(
                                            GithubStoreGraph.DetailsScreen(
                                                repositoryId = repoId,
                                            ),
                                        )
                                    },
                                    onNavigateToUser = { username ->
                                        navController.navigate(
                                            GithubStoreGraph.DeveloperProfileScreen(username = username),
                                        )
                                    },
                                    onNavigateToAuthentication = {
                                        navController.navigate(GithubStoreGraph.AuthenticationScreen)
                                    },
                                    onOpenRoutingSettings = {
                                        navController.navigate(GithubStoreGraph.MirrorPickerScreen)
                                    },
                                    viewModel =
                                        koinViewModel {
                                            parametersOf(args.username)
                                        },
                                )
                            }

                            composable<GithubStoreGraph.AuthenticationScreen> {
                                AuthenticationRoot(
                                    onNavigateToHome = {
                                        // Signing in to write a review goes back to it; the Reviews screen
                                        // picks the session up and opens the composer it was asked for.
                                        val fromReviews =
                                            navController.previousBackStackEntry
                                                ?.destination
                                                ?.route
                                                ?.contains("ReviewsScreen") == true
                                        if (fromReviews) {
                                            navController.navigateUp()
                                        } else {
                                            navController.navigate(GithubStoreGraph.ExploreScreen) {
                                                popUpTo(0) {
                                                    inclusive = true
                                                }
                                            }
                                        }
                                    },
                                )
                            }

                            composable<GithubStoreGraph.FavouritesScreen> {
                                val favouritesViewModel: FavouritesViewModel = koinViewModel()
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = favouritesViewModel.sceneTicket) {
                                    FavouritesRoot(
                                        onNavigateBack = {
                                            navController.navigateUp()
                                        },
                                        onNavigateToDetails = { repoId, owner, repo, sourceHost ->
                                            navController.navigate(
                                                GithubStoreGraph.DetailsScreen(
                                                    repositoryId = repoId,
                                                    owner = owner,
                                                    repo = repo,
                                                    sourceHost = sourceHost,
                                                ),
                                            )
                                        },
                                        onNavigateToDeveloperProfile = { username ->
                                            navController.navigate(
                                                GithubStoreGraph.DeveloperProfileScreen(
                                                    username = username,
                                                ),
                                            )
                                        },
                                        onNavigateToImportStars = {
                                            navController.navigate(GithubStoreGraph.ImportStarsScreen)
                                        },
                                        viewModel = favouritesViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.StarredReposScreen> {
                                val starredReposViewModel: StarredReposViewModel = koinViewModel()
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = starredReposViewModel.sceneTicket) {
                                    StarredReposRoot(
                                        onNavigateBack = {
                                            navController.navigateUp()
                                        },
                                        onNavigateToDetails = { repoId ->
                                            navController.navigate(
                                                GithubStoreGraph.DetailsScreen(
                                                    repositoryId = repoId,
                                                ),
                                            )
                                        },
                                        onNavigateToAuthentication = {
                                            navController.navigate(
                                                GithubStoreGraph.AuthenticationScreen,
                                            )
                                        },
                                        onNavigateToDeveloperProfile = { username ->
                                            navController.navigate(
                                                GithubStoreGraph.DeveloperProfileScreen(
                                                    username = username,
                                                ),
                                            )
                                        },
                                        viewModel = starredReposViewModel,
                                    )
                                }
                            }

                            composable<GithubStoreGraph.StarredPickerScreen> {
                                val starredPickerViewModel: StarredPickerViewModel = koinViewModel()
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = starredPickerViewModel.sceneTicket) {
                                    StarredPickerRoot(
                                        viewModel = starredPickerViewModel,
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToDetails = { repoId, owner, repo ->
                                            navController.navigate(
                                                GithubStoreGraph.DetailsScreen(
                                                    repositoryId = repoId,
                                                    owner = owner,
                                                    repo = repo,
                                                ),
                                            )
                                        },
                                    )
                                }
                            }

                            composable<GithubStoreGraph.ImportStarsScreen> {
                                val importStarsViewModel: ImportStarsViewModel = koinViewModel()
                                ProvideSceneTicket(sceneRegistry = sceneRegistry, ticket = importStarsViewModel.sceneTicket) {
                                    ImportStarsRoot(
                                        viewModel = importStarsViewModel,
                                        onNavigateBack = { navController.navigateUp() },
                                        onNavigateToDetails = { repoId, owner, repo ->
                                            navController.navigate(
                                                GithubStoreGraph.DetailsScreen(
                                                    repositoryId = repoId,
                                                    owner = owner,
                                                    repo = repo,
                                                ),
                                            )
                                        },
                                    )
                                }
                            }

                            profileGraph(
                                navController = navController,
                                unreadAnnouncementsCount = announcementsViewModel.unreadCount,
                                tabCard = tabCard,
                                sharedTransitionScope = this@SharedTransitionLayout,
                            )

                            composable<GithubStoreGraph.RecentlyViewedScreen> {
                                RecentlyViewedRoot(
                                    onNavigateBack = {
                                        navController.navigateUp()
                                    },
                                    onNavigateToDetails = { repoId, owner, repo, sourceHost ->
                                        navController.navigate(
                                            GithubStoreGraph.DetailsScreen(
                                                repositoryId = repoId,
                                                owner = owner,
                                                repo = repo,
                                                sourceHost = sourceHost,
                                            ),
                                        )
                                    },
                                    onNavigateToDeveloperProfile = { username ->
                                        navController.navigate(
                                            GithubStoreGraph.DeveloperProfileScreen(
                                                username = username,
                                            ),
                                        )
                                    },
                                )
                            }

                            composable<GithubStoreGraph.MirrorPickerScreen> {
                                MirrorPickerRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                    onOpenConnectivitySettings = {
                                        TweaksDeepLinkBus.requestConnectivitySection()
                                        navController.navigate(GithubStoreGraph.TweaksScreen)
                                    },
                                )
                            }

                            composable<GithubStoreGraph.WhatsNewHistoryScreen> {
                                val historyEntries by whatsNewViewModel.historyEntries.collectAsStateWithLifecycle()
                                WhatsNewHistoryScreen(
                                    entries = historyEntries,
                                    onNavigateBack = { navController.navigateUp() },
                                )
                            }

                            composable<GithubStoreGraph.AnnouncementsScreen> {
                                val announcementsState by announcementsViewModel.state.collectAsStateWithLifecycle()
                                AnnouncementsScreen(
                                    state = announcementsState,
                                    onAction = announcementsViewModel::onAction,
                                    onNavigateBack = { navController.navigateUp() },
                                )
                            }

                            composable<GithubStoreGraph.TweaksScreen> {
                                TweaksRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToHostTokens = {
                                        navController.navigate(GithubStoreGraph.HostTokensScreen) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onNavigateToMirrorPicker = {
                                        navController.navigate(GithubStoreGraph.MirrorPickerScreen) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onNavigateToSkippedUpdates = {
                                        navController.navigate(GithubStoreGraph.SkippedUpdatesScreen) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onNavigateToHiddenRepositories = {
                                        navController.navigate(GithubStoreGraph.HiddenRepositoriesScreen) {
                                            launchSingleTop = true
                                        }
                                    },
                                )
                            }

                            composable<GithubStoreGraph.AboutScreen> {
                                AppInfoRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToLicenses = {
                                        navController.navigate(GithubStoreGraph.LicensesScreen) {
                                            launchSingleTop = true
                                        }
                                    },
                                )
                            }

                            composable<GithubStoreGraph.LicensesScreen> {
                                LicensesRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                )
                            }

                            composable<GithubStoreGraph.SkippedUpdatesScreen> {
                                SkippedUpdatesRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                )
                            }

                            composable<GithubStoreGraph.HiddenRepositoriesScreen> {
                                HiddenRepositoriesRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                )
                            }

                            composable<GithubStoreGraph.HostTokensScreen> {
                                HostTokensRoot(
                                    onNavigateBack = { navController.popBackStack() },
                                )
                            }

                            composable<GithubStoreGraph.AppsScreen> { backStackEntry ->
                                LaunchedEffect(backStackEntry) {
                                    val handle = backStackEntry.savedStateHandle
                                    val openLinkSheet =
                                        handle.get<Boolean>(EXTERNAL_IMPORT_OPEN_LINK_SHEET_KEY)
                                    if (openLinkSheet == true) {
                                        handle.remove<Boolean>(EXTERNAL_IMPORT_OPEN_LINK_SHEET_KEY)
                                        appsViewModel.onAction(zed.rainxch.apps.presentation.AppsAction.OnAddByLinkClick)
                                    }
                                }
                                val listDetailState = rememberAdaptiveListDetailState()
                                val pickRepoTitle =
                                    stringResource(Res.string.adaptive_pick_repo_title)
                                val pickRepoSubtitle =
                                    stringResource(Res.string.adaptive_pick_repo_subtitle)
                                CompositionLocalProvider(
                                    LocalSharedTransitionScope provides this@SharedTransitionLayout,
                                    LocalAnimatedVisibilityScope provides this@composable,
                                    LocalTabCardSlot provides tabCard?.slot(tabIdOf(GithubStoreGraph.AppsScreen)),
                                ) {
                                    AdaptiveListDetailScaffold(
                                        state = listDetailState,
                                        emptyPaneTitle = pickRepoTitle,
                                        emptyPaneSubtitle = pickRepoSubtitle,
                                        list = { isExpanded ->
                                            ProvideSceneTicket(
                                                sceneRegistry = sceneRegistry,
                                                ticket = SceneTicket(SceneSlot.AppsTab, "apps"),
                                            ) {
                                                AppsRoot(
                                                    onNavigateBack = {
                                                        navController.navigateUp()
                                                    },
                                                    onNavigateToRepo = { repoId, sourceHost, owner, repo, packageName ->
                                                        if (isExpanded) {
                                                            listDetailState.select(
                                                                AdaptiveDetailArgs(
                                                                    repositoryId = repoId,
                                                                    isComingFromUpdate = true,
                                                                    sourceHost = sourceHost,
                                                                    owner = owner,
                                                                    repo = repo,
                                                                    packageName = packageName,
                                                                ),
                                                            )
                                                        } else {
                                                            navController.navigate(
                                                                GithubStoreGraph.DetailsScreen(
                                                                    repositoryId = repoId,
                                                                    isComingFromUpdate = true,
                                                                    sourceHost = sourceHost,
                                                                    owner = owner.orEmpty(),
                                                                    repo = repo.orEmpty(),
                                                                    packageName = packageName,
                                                                ),
                                                            )
                                                        }
                                                    },
                                                    onNavigateToExternalImport = {
                                                        navController.navigate(GithubStoreGraph.ExternalImportScreen)
                                                    },
                                                    onNavigateToStarredPicker = {
                                                        navController.navigate(GithubStoreGraph.StarredPickerScreen)
                                                    },
                                                    viewModel = appsViewModel,
                                                    state = appsState,
                                                )
                                            }
                                        },
                                        detail = { detailArgs ->
                                            AdaptiveDetailPaneContent(
                                                args = detailArgs,
                                                navController = navController,
                                                onCrossNavToRepo = { newArgs ->
                                                    listDetailState.select(
                                                        newArgs,
                                                    )
                                                },
                                                onClearPane = { listDetailState.clear() },
                                            )
                                        },
                                    )
                                }
                            }

                            composable<GithubStoreGraph.ExternalImportScreen> {
                                ExternalImportRoot(
                                    onNavigateBack = {
                                        navController.navigateUp()
                                    },
                                    onNavigateToDetails = { repoId ->
                                        navController.navigate(
                                            GithubStoreGraph.DetailsScreen(
                                                repositoryId = repoId,
                                                isComingFromUpdate = true,
                                            ),
                                        )
                                    },
                                    onAddManually = {
                                        navController.previousBackStackEntry
                                            ?.savedStateHandle
                                            ?.set(EXTERNAL_IMPORT_OPEN_LINK_SHEET_KEY, true)
                                        navController.navigateUp()
                                    },
                                )
                            }
                        }
                    }

                    if (showBottomBar) {
                        BottomNavigation(
                            modifier =
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .onGloballyPositioned {
                                        bottomBarHeight = with(density) { it.size.height.toDp() }
                                    },
                            currentScreen = currentScreen,
                            onNavigate = {
                                navController.navigate(it) {
                                    popUpTo(GithubStoreGraph.ExploreScreen) {
                                        saveState = true
                                    }

                                    launchSingleTop = true
                                    restoreState = it != GithubStoreGraph.ExploreScreen
                                }
                            },
                            isUpdateAvailable = appsState.apps.any { it.installedApp.isUpdateAvailable },
                            onSearch = { navController.navigate(GithubStoreGraph.SearchScreen()) },
                            hasUnreadAnnouncements = announcementsUnreadCount > 0,
                            tabCard = tabCard,
                        )
                    }
                }
            }
        }
    }
}
