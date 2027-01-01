package zed.rainxch.githubstore.app.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.toRoute
import zed.rainxch.core.presentation.navigation.GithubStoreGraph

fun NavBackStackEntry?.bottomNavIndex(): Int? {
    val destination = this?.destination ?: return null
    return when {
        destination.hasRoute<GithubStoreGraph.ExploreScreen>() -> 0
        destination.hasRoute<GithubStoreGraph.ChartsScreen>() -> 1
        destination.hasRoute<GithubStoreGraph.AppsScreen>() -> 2
        destination.hierarchy.any { it.hasRoute<GithubStoreGraph.ProfileGraph.ProfileScreen>() } -> 3
        else -> null
    }
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
fun NavBackStackEntry?.getCurrentScreen(): GithubStoreGraph? {
    if (this == null) return null
    val dest = destination
    return when {
        dest.hasRoute<GithubStoreGraph.ExploreScreen>() -> GithubStoreGraph.ExploreScreen
        dest.hasRoute<GithubStoreGraph.ChartsScreen>() -> GithubStoreGraph.ChartsScreen
        dest.hasRoute<GithubStoreGraph.SearchScreen>() -> toRoute<GithubStoreGraph.SearchScreen>()
        dest.hasRoute<GithubStoreGraph.AuthenticationScreen>() -> GithubStoreGraph.AuthenticationScreen
        dest.hasRoute<GithubStoreGraph.DetailsScreen>() -> toRoute<GithubStoreGraph.DetailsScreen>()
        dest.hasRoute<GithubStoreGraph.DeveloperProfileScreen>() -> toRoute<GithubStoreGraph.DeveloperProfileScreen>()
        dest.hierarchy.any { it.hasRoute<GithubStoreGraph.ProfileGraph.ProfileScreen>() } -> GithubStoreGraph.ProfileGraph.ProfileScreen
        dest.hasRoute<GithubStoreGraph.TweaksScreen>() -> GithubStoreGraph.TweaksScreen
        dest.hasRoute<GithubStoreGraph.MirrorPickerScreen>() -> GithubStoreGraph.MirrorPickerScreen
        dest.hasRoute<GithubStoreGraph.RecentlyViewedScreen>() -> GithubStoreGraph.RecentlyViewedScreen
        dest.hasRoute<GithubStoreGraph.FavouritesScreen>() -> GithubStoreGraph.FavouritesScreen
        dest.hasRoute<GithubStoreGraph.StarredReposScreen>() -> GithubStoreGraph.StarredReposScreen
        dest.hasRoute<GithubStoreGraph.AppsScreen>() -> GithubStoreGraph.AppsScreen
        dest.hasRoute<GithubStoreGraph.WhatsNewHistoryScreen>() -> GithubStoreGraph.WhatsNewHistoryScreen
        dest.hasRoute<GithubStoreGraph.AnnouncementsScreen>() -> GithubStoreGraph.AnnouncementsScreen
        else -> null
    }
}
