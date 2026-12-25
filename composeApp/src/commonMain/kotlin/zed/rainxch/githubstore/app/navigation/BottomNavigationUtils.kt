package zed.rainxch.githubstore.app.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Search
import zed.rainxch.core.presentation.icons.filled.Apps
import zed.rainxch.core.presentation.icons.filled.Explore
import zed.rainxch.core.presentation.icons.filled.Leaderboard
import zed.rainxch.core.presentation.icons.filled.Person2
import zed.rainxch.core.presentation.icons.outlined.Apps
import zed.rainxch.core.presentation.icons.outlined.Explore
import zed.rainxch.core.presentation.icons.outlined.Leaderboard
import zed.rainxch.core.presentation.icons.outlined.Person2
import zed.rainxch.core.presentation.navigation.GithubStoreGraph
import zed.rainxch.githubstore.core.presentation.res.*

object BottomNavigationUtils {
    fun items(): List<BottomNavigationItem> =
        listOf(
            BottomNavigationItem(
                titleRes = Res.string.bottom_nav_explore_title,
                iconOutlined = Icons.Outlined.Explore,
                iconFilled = Icons.Filled.Explore,
                screen = GithubStoreGraph.ExploreScreen,
            ),
            BottomNavigationItem(
                titleRes = Res.string.bottom_nav_top_charts_title,
                iconOutlined = Icons.Outlined.Leaderboard,
                iconFilled = Icons.Filled.Leaderboard,
                screen = GithubStoreGraph.ChartsScreen,
            ),
            BottomNavigationItem(
                titleRes = Res.string.bottom_nav_search_title,
                iconOutlined = Icons.Outlined.Search,
                iconFilled = Icons.Filled.Search,
                screen = GithubStoreGraph.SearchScreen(),
            ),
            BottomNavigationItem(
                titleRes = Res.string.bottom_nav_apps_title,
                iconOutlined = Icons.Outlined.Apps,
                iconFilled = Icons.Filled.Apps,
                screen = GithubStoreGraph.AppsScreen,
            ),
            BottomNavigationItem(
                titleRes = Res.string.bottom_nav_profile_title,
                iconOutlined = Icons.Outlined.Person2,
                iconFilled = Icons.Filled.Person2,
                screen = GithubStoreGraph.ProfileGraph.ProfileScreen,
            ),
        )

    // The bottom bar leaves Search out: Classic's tab card has a search field, Manga's Explore and
    // Top Charts a search button. The Desktop sidebar keeps it.
    fun allowedScreens(): List<BottomNavigationItem> = items().filterNot { it.screen is GithubStoreGraph.SearchScreen }
}
