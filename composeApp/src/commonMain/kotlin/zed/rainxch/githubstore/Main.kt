package zed.rainxch.githubstore

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.apps.presentation.AppsAutoUpdateCheckController
import zed.rainxch.core.data.network.CoilHttpClientProvider
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.presentation.ProfileAvatarSpec
import zed.rainxch.core.presentation.components.createKomiImageLoader
import zed.rainxch.core.presentation.locals.applyBackgroundResidentMedia
import zed.rainxch.core.presentation.personality.classic.systemWallpaperColorScheme
import zed.rainxch.core.presentation.personality.classicPersonality
import zed.rainxch.core.presentation.personality.mangaPersonality
import zed.rainxch.core.presentation.personality.toMangaAccent
import zed.rainxch.core.presentation.personality.toMangaPaper
import zed.rainxch.core.presentation.personality.utils.PersonalityTheme
import zed.rainxch.core.presentation.utils.ObserveTimeZoneChanges
import zed.rainxch.githubstore.app.components.DatabaseNoticeDialog
import zed.rainxch.githubstore.app.components.RateLimitDialog
import zed.rainxch.githubstore.app.components.SessionExpiredDialog
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.githubstore.app.navigation.AppNavigation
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

    val coilHttpClientProvider: CoilHttpClientProvider = koinInject()
    setSingletonImageLoaderFactory { context ->
        createKomiImageLoader(
            context = context,
            httpClientProvider = { coilHttpClientProvider.client },
        )
    }

    if (!mainState.isAppearanceLoaded) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    val autoUpdateCheckController: AppsAutoUpdateCheckController = koinInject()
    LaunchedEffect(Unit) {
        withFrameNanos { }
        onContentPainted()
        launch(Dispatchers.Default) {
            autoUpdateCheckController.onFirstFramePainted()
        }
    }

    val imageContext = LocalPlatformContext.current
    val avatarSizePx = with(LocalDensity.current) { ProfileAvatarSpec.Size.roundToPx() }
    DisposableEffect(mainState.signedInAvatarUrl, avatarSizePx, imageContext) {
        val url = mainState.signedInAvatarUrl
        val disposable =
            url?.let {
                SingletonImageLoader.get(imageContext).enqueue(
                    ImageRequest
                        .Builder(imageContext)
                        .data(it)
                        .size(avatarSizePx)
                        .applyBackgroundResidentMedia()
                        .build(),
                )
            }
        onDispose {
            disposable?.dispose()
        }
    }

    val currentScreen = navController.currentBackStackEntryAsState().value.getCurrentScreen()

    HandleKeyboardEvents(navController)

    HandleDesktopToolbarDeeplinks(
        deepLinkUris = pendingDeepLinks,
        onDeepLinkConsumed = onDeepLinkConsumed,
        navController = navController,
    )

    val isEscapeScreen =
        currentScreen is GithubStoreGraph.AuthenticationScreen ||
            currentScreen is GithubStoreGraph.TweaksScreen ||
            currentScreen is GithubStoreGraph.MirrorPickerScreen
    LaunchedEffect(isEscapeScreen, mainState.showRateLimitDialog) {
        if (isEscapeScreen && mainState.showRateLimitDialog) {
            mainViewModel.onAction(MainAction.DismissRateLimitDialog)
        }
    }

    val resolvedDarkTheme = mainState.isDarkTheme ?: isSystemInDarkTheme()

    val personality =
        when (mainState.personality) {
            AppPersonality.MANGA -> {
                mangaPersonality(
                    paper = mainState.mangaPaper.toMangaPaper(),
                    accent = mainState.accent.toMangaAccent(),
                )
            }

            AppPersonality.CLASSIC -> {
                val wallpaper = if (mainState.accent == AccentId.WALLPAPER) systemWallpaperColorScheme(resolvedDarkTheme) else null
                remember(resolvedDarkTheme, mainState.isAmoledTheme, mainState.accent, wallpaper) {
                    classicPersonality(
                        dark = resolvedDarkTheme,
                        amoled = mainState.isAmoledTheme,
                        accent = mainState.accent,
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

        if (mainState.showRateLimitDialog && mainState.rateLimitInfo != null && !isEscapeScreen) {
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
                onOpenConnectionSettings = {
                    mainViewModel.onAction(MainAction.DismissRateLimitDialog)
                    navController.navigate(GithubStoreGraph.MirrorPickerScreen)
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

        mainState.databaseNotice?.let { notice ->
            DatabaseNoticeDialog(
                outcome = notice.outcome,
                backupPath = notice.backupPath,
                onDismiss = { mainViewModel.onAction(MainAction.DismissDatabaseNotice) },
            )
        }

        val pendingEntry by whatsNewViewModel.pendingEntry.collectAsStateWithLifecycle()

        pendingEntry?.let { entryToShow ->
            val onHomeScreen = currentScreen is GithubStoreGraph.ExploreScreen

            if (onHomeScreen && !mainState.showRateLimitDialog && mainState.databaseNotice == null) {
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
