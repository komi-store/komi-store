package zed.rainxch.githubstore

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.request.ImageRequest
import kotlinx.coroutines.channels.Channel
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.data.network.DiscoveryClientProvider
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.presentation.ProfileAvatarSpec
import zed.rainxch.core.presentation.personality.classic.systemWallpaperColorScheme
import zed.rainxch.core.presentation.personality.classicPersonality
import zed.rainxch.core.presentation.personality.mangaPersonality
import zed.rainxch.core.presentation.personality.toMangaAccent
import zed.rainxch.core.presentation.personality.toMangaPaper
import zed.rainxch.core.presentation.personality.utils.PersonalityTheme
import zed.rainxch.core.presentation.utils.ObserveTimeZoneChanges
import zed.rainxch.githubstore.app.components.RateLimitDialog
import zed.rainxch.githubstore.app.components.SessionExpiredDialog
import zed.rainxch.githubstore.app.components.ThemeOnboardingSheet
import zed.rainxch.githubstore.app.images.appImageLoader
import zed.rainxch.githubstore.app.navigation.AppNavigation
import zed.rainxch.githubstore.app.navigation.GithubStoreGraph
import zed.rainxch.githubstore.app.navigation.getCurrentScreen
import zed.rainxch.githubstore.app.whatsnew.WhatsNewSheet
import zed.rainxch.githubstore.utils.HandleDesktopToolbarDeeplinks
import zed.rainxch.githubstore.utils.HandleKeyboardEvents
import zed.rainxch.profile.presentation.whatsnew.WhatsNewViewModel

@Composable
fun App(
    deepLinkUri: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
    onResolvedDarkTheme: (Boolean) -> Unit = {},
    onContentPainted: () -> Unit = {},
) {
    val mainViewModel: MainViewModel = koinViewModel()
    val whatsNewViewModel: WhatsNewViewModel = koinViewModel()

    val mainState by mainViewModel.state.collectAsStateWithLifecycle()

    ObserveTimeZoneChanges()

    val navController = rememberNavController()

    val pendingDeepLinks = remember { Channel<String>(Channel.UNLIMITED) }
    LaunchedEffect(deepLinkUri) {
        deepLinkUri?.let { pendingDeepLinks.trySend(it) }
    }

    val imageClientProvider = koinInject<DiscoveryClientProvider>()
    setSingletonImageLoaderFactory { context -> appImageLoader(context) { imageClientProvider.client } }

    if (!mainState.isAppearanceLoaded) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    LaunchedEffect(Unit) { onContentPainted() }

    val imageContext = LocalPlatformContext.current
    val avatarSizePx = with(LocalDensity.current) { ProfileAvatarSpec.Size.roundToPx() }
    LaunchedEffect(mainState.signedInAvatarUrl, avatarSizePx) {
        mainState.signedInAvatarUrl?.let { url ->
            runCatching {
                SingletonImageLoader.get(imageContext).enqueue(
                    ImageRequest
                        .Builder(imageContext)
                        .data(url)
                        .size(avatarSizePx)
                        .build(),
                )
            }
        }
    }

    val currentScreen = navController.currentBackStackEntryAsState().value.getCurrentScreen()

    HandleKeyboardEvents(navController)

    HandleDesktopToolbarDeeplinks(
        deepLinkUris = pendingDeepLinks,
        onDeepLinkConsumed = onDeepLinkConsumed,
        navController = navController,
    )

    val onAuthScreen = currentScreen is GithubStoreGraph.AuthenticationScreen
    LaunchedEffect(onAuthScreen, mainState.showRateLimitDialog) {
        if (onAuthScreen && mainState.showRateLimitDialog) {
            mainViewModel.onAction(MainAction.DismissRateLimitDialog)
        }
    }

    val resolvedDarkTheme = mainState.isDarkTheme ?: isSystemInDarkTheme()
    val activePersonality = mainState.onboardingPreviewPersonality ?: mainState.personality
    val activeAccent = mainState.onboardingPreviewAccent ?: mainState.accent

    val personality =
        when (activePersonality) {
            AppPersonality.MANGA -> {
                mangaPersonality(
                    paper = mainState.mangaPaper.toMangaPaper(),
                    accent = activeAccent.toMangaAccent(),
                )
            }

            AppPersonality.CLASSIC -> {
                val wallpaper = if (activeAccent == AccentId.WALLPAPER) systemWallpaperColorScheme(resolvedDarkTheme) else null
                remember(resolvedDarkTheme, mainState.isAmoledTheme, activeAccent, wallpaper) {
                    classicPersonality(
                        dark = resolvedDarkTheme,
                        amoled = mainState.isAmoledTheme,
                        accent = activeAccent,
                        wallpaper = wallpaper,
                    )
                }
            }
        }

    LaunchedEffect(personality.colors.isDark) { onResolvedDarkTheme(personality.colors.isDark) }

    PersonalityTheme(personality, languageTag = mainState.appLanguageTag) {
        AppNavigation(
            navController = navController,
            isScrollbarEnabled = mainState.isScrollbarEnabled,
            contentWidth = mainState.contentWidth,
        )

        if (mainState.showRateLimitDialog && mainState.rateLimitInfo != null && !onAuthScreen) {
            RateLimitDialog(
                rateLimitInfo = mainState.rateLimitInfo!!,
                isAuthenticated = mainState.isLoggedIn,
                onDismiss = {
                    mainViewModel.onAction(MainAction.DismissRateLimitDialog)
                },
                onSignIn = {
                    mainViewModel.onAction(MainAction.DismissRateLimitDialog)

                    navController.navigate(GithubStoreGraph.AuthenticationScreen)
                },
            )
        }

        if (mainState.showSessionExpiredDialog) {
            SessionExpiredDialog(
                onDismiss = {
                    mainViewModel.onAction(MainAction.DismissSessionExpiredDialog)
                },
                onSignIn = {
                    mainViewModel.onAction(MainAction.DismissSessionExpiredDialog)
                    navController.navigate(GithubStoreGraph.AuthenticationScreen)
                },
            )
        }

        val pendingEntry by whatsNewViewModel.pendingEntry.collectAsStateWithLifecycle()
        val onHomeScreen = currentScreen is GithubStoreGraph.ExploreScreen

        val dialogsClear = !mainState.showRateLimitDialog && !mainState.showSessionExpiredDialog
        if (mainState.showThemeOnboarding && onHomeScreen && dialogsClear) {
            ThemeOnboardingSheet(
                selectedPersonality = activePersonality,
                selectedAccent = activeAccent,
                onSelectPersonality = { mainViewModel.onAction(MainAction.SelectOnboardingPersonality(it)) },
                onSelectAccent = { mainViewModel.onAction(MainAction.SelectOnboardingAccent(it)) },
                onConfirm = {
                    mainViewModel.onAction(
                        MainAction.CompleteThemeOnboarding(
                            personality = activePersonality,
                            accent = activeAccent,
                        ),
                    )
                },
                onSkip = { mainViewModel.onAction(MainAction.SkipThemeOnboarding) },
            )
        } else {
            pendingEntry?.let { entryToShow ->
                if (onHomeScreen && !mainState.showRateLimitDialog) {
                    val hasHistory by whatsNewViewModel.hasHistory.collectAsStateWithLifecycle()

                    WhatsNewSheet(
                        entry = entryToShow,
                        showHistoryAction = hasHistory,
                        onDismiss = { whatsNewViewModel.markSeen() },
                        onViewHistory = {
                            whatsNewViewModel.markSeen()
                            navController.navigate(GithubStoreGraph.WhatsNewHistoryScreen)
                        },
                    )
                }
            }
        }
    }
}
