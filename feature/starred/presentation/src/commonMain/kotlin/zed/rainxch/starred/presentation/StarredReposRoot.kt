package zed.rainxch.starred.presentation

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridScope
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.material.icons.Icons
import zed.rainxch.core.presentation.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.foundation.layout.Row
import zed.rainxch.core.presentation.components.surfaces.KomiSurface
import zed.rainxch.core.presentation.components.surfaces.KomiSurfaceElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.presentation.components.ScrollbarContainer
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.bars.KomiTopBarSize
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.buttons.KomiIconButton
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.inputs.KomiTextField
import zed.rainxch.core.presentation.components.overlays.KomiDropdown
import zed.rainxch.core.presentation.components.overlays.KomiMenuItem
import zed.rainxch.core.presentation.components.progress.KomiCircularProgress
import zed.rainxch.core.presentation.components.refresh.KomiPullToRefresh
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.locals.LocalScrollbarEnabled
import zed.rainxch.core.presentation.personality.utils.PersonalityPreview
import zed.rainxch.core.presentation.utils.arrowKeyScroll
import zed.rainxch.githubstore.core.presentation.res.*
import zed.rainxch.starred.presentation.components.StarredRepositoryItem
import zed.rainxch.starred.presentation.model.StarredSortRule
import zed.rainxch.starred.presentation.res.Res as StarredRes
import zed.rainxch.starred.presentation.res.starred_load_more

@Composable
fun StarredReposRoot(
    onNavigateBack: () -> Unit,
    onNavigateToDetails: (repoId: Long, owner: String, repo: String) -> Unit,
    onNavigateToDeveloperProfile: (username: String) -> Unit,
    onNavigateToAuthentication: () -> Unit,
    viewModel: StarredReposViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    StarredReposScreen(
        state = state,
        onAction = { action ->
            when (action) {
                StarredReposAction.OnNavigateBackClick -> {
                    onNavigateBack()
                }

                is StarredReposAction.OnRepositoryClick -> {
                    onNavigateToDetails(action.repository.repoId, action.repository.repoOwner, action.repository.repoName)
                }

                is StarredReposAction.OnDeveloperProfileClick -> {
                    onNavigateToDeveloperProfile(action.username)
                }

                StarredReposAction.OnSignInClick -> {
                    onNavigateToAuthentication()
                }

                else -> {
                    viewModel.onAction(action)
                }
            }
        },
    )
}

@Composable
fun StarredReposScreen(
    state: StarredReposState,
    onAction: (StarredReposAction) -> Unit,
) {
    KomiScaffold(
        topBar = {
            StarredTopBar(
                subtitle = state.lastSyncSubtitle,
                isSyncing = state.isSyncing,
                sortRule = state.sortRule,
                hasRepos = state.starredRepositories.isNotEmpty(),
                onAction = onAction,
            )
        },
    ) { innerPadding ->
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            when {
                !state.isAuthenticated -> {
                    EmptyStateContent(
                        title = stringResource(Res.string.sign_in_required),
                        message = stringResource(Res.string.sign_in_with_github_for_stars),
                        icon = Icons.Default.Star,
                        actionText = stringResource(Res.string.sign_in_with_github),
                        onActionClick = {
                            onAction(StarredReposAction.OnSignInClick)
                        },
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                state.isLoading -> {
                    KomiCircularProgress(
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                state.starredRepositories.isEmpty() && !state.isSyncing -> {
                    EmptyStateContent(
                        title = stringResource(Res.string.no_starred_repos),
                        message = stringResource(Res.string.star_repos_hint),
                        icon = Icons.Default.Star,
                        actionText = if (state.errorMessage != null) stringResource(Res.string.retry) else null,
                        onActionClick =
                            if (state.errorMessage != null) {
                                {
                                    onAction(StarredReposAction.OnRetrySync)
                                }
                            } else {
                                null
                            },
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (state.starredRepositories.isNotEmpty()) {
                            StarredSearchBar(
                                query = state.searchQuery,
                                onQueryChange = { onAction(StarredReposAction.OnSearchChange(it)) },
                            )
                        }

                        KomiPullToRefresh(
                            isRefreshing = state.isSyncing,
                            onRefresh = {
                                onAction(StarredReposAction.OnRefresh)
                            },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            val gridState = rememberLazyStaggeredGridState()
                            val isScrollbarEnabled = LocalScrollbarEnabled.current
                            ScrollbarContainer(
                                gridState = gridState,
                                enabled = isScrollbarEnabled,
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                LazyVerticalStaggeredGrid(
                                    state = gridState,
                                    columns = StaggeredGridCells.Adaptive(350.dp),
                                    verticalItemSpacing = 12.dp,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 12.dp
                                    ),
                                    modifier = Modifier.fillMaxSize()
                                        .arrowKeyScroll(gridState, autoFocus = true),
                                ) {
                                    notInstallableHint(state, onAction)
                                    items(
                                        items = state.filteredRepositories,
                                        key = { it.repoId },
                                    ) { repo ->
                                        StarredRepositoryItem(
                                            repository = repo,
                                            onToggleFavoriteClick = {
                                                onAction(StarredReposAction.OnToggleFavorite(repo))
                                            },
                                            onItemClick = {
                                                onAction(StarredReposAction.OnRepositoryClick(repo))
                                            },
                                            onDevProfileClick = {
                                                onAction(
                                                    StarredReposAction.OnDeveloperProfileClick(
                                                        repo.repoOwner
                                                    )
                                                )
                                            },
                                            modifier = Modifier.animateItem(),
                                        )
                                    }
                                    if (state.isLoadingMore) {
                                        item(
                                            key = "load_more_progress",
                                            span = StaggeredGridItemSpan.FullLine,
                                        ) {
                                            Box(
                                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                KomiCircularProgress(modifier = Modifier.size(24.dp))
                                            }
                                        }
                                    } else if (state.loadMoreErrorMessage != null) {
                                        item(
                                            key = "load_more_error",
                                            span = StaggeredGridItemSpan.FullLine,
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                KomiText(
                                                    text = state.loadMoreErrorMessage,
                                                    role = KomiTextRole.Body,
                                                    color = LocalPersonality.current.colors.error,
                                                    textAlign = TextAlign.Center,
                                                )
                                                KomiButton(
                                                    onClick = {
                                                        onAction(StarredReposAction.OnLoadMore)
                                                    },
                                                    label = stringResource(Res.string.retry),
                                                    variant = KomiButtonVariant.Text,
                                                    size = KomiButtonSize.Sm,
                                                )
                                            }
                                        }
                                    } else if (state.hasMore) {
                                        item(
                                            key = "load_more",
                                            span = StaggeredGridItemSpan.FullLine,
                                        ) {
                                            Box(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                KomiButton(
                                                    onClick = {
                                                        onAction(StarredReposAction.OnLoadMore)
                                                    },
                                                    label = stringResource(StarredRes.string.starred_load_more),
                                                    variant = KomiButtonVariant.Tonal,
                                                    size = KomiButtonSize.Sm,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            state.errorMessage?.let { message ->
                val colors = LocalPersonality.current.colors
                KomiSurface(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp)
                            .fillMaxWidth(),
                    elevation = KomiSurfaceElevation.Raised,
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 8.dp,
                        top = 8.dp,
                        bottom = 8.dp
                    ),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KomiText(
                            text = message,
                            role = KomiTextRole.Body,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        KomiButton(
                            onClick = { onAction(StarredReposAction.OnRetrySync) },
                            label = stringResource(Res.string.retry),
                            variant = KomiButtonVariant.Text,
                            size = KomiButtonSize.Sm,
                        )
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clickable { onAction(StarredReposAction.OnDismissError) },
                            contentAlignment = Alignment.Center,
                        ) {
                            KomiIcon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(Res.string.dismiss),
                                tint = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun LazyStaggeredGridScope.notInstallableHint(
    state: StarredReposState,
    onAction: (StarredReposAction) -> Unit,
) {
    if (state.notInstallableCount > 0 || state.notCheckedCount > 0) {
        item(
            key = "not_installable_hint",
            span = StaggeredGridItemSpan.FullLine,
        ) {
            NotInstallableHint(
                count = state.notInstallableCount,
                notCheckedCount = state.notCheckedCount,
                showingAll = state.showAllStarred,
                onToggle = {
                    onAction(StarredReposAction.OnToggleShowAllStarred)
                },
            )
        }
    }
}

@Composable
private fun StarredTopBar(
    subtitle: String?,
    isSyncing: Boolean,
    sortRule: StarredSortRule,
    hasRepos: Boolean,
    onAction: (StarredReposAction) -> Unit,
) {
    val sortEntries = StarredSortRule.entries
        .map { rule ->
            KomiMenuItem(
                id = rule.name,
                label = stringResource(
                    when (rule) {
                        StarredSortRule.RecentlyStarred -> Res.string.starred_picker_sort_recent
                        StarredSortRule.NameAsc -> Res.string.starred_picker_sort_alphabetical
                        StarredSortRule.StarsDesc -> Res.string.starred_picker_sort_stars
                    }
                ),
            )
        }
        .toPersistentList()

    KomiTopBar(
        title = stringResource(Res.string.starred_repositories),
        subtitle = subtitle,
        size = KomiTopBarSize.Compact,
        onBack = { onAction(StarredReposAction.OnNavigateBackClick) },
        actions = if (isSyncing || hasRepos) {
            {
                if (isSyncing) {
                    KomiCircularProgress(modifier = Modifier.size(24.dp))
                }

                if (hasRepos) {
                    KomiDropdown(
                        entries = sortEntries,
                        value = sortRule.name,
                        onSelect = { item ->
                            onAction(StarredReposAction.OnSortRuleSelected(StarredSortRule.valueOf(item.id)))
                        },
                        trigger = { onClick ->
                            KomiIconButton(
                                icon = Icons.AutoMirrored.Rounded.Sort,
                                contentDescription = stringResource(Res.string.sort_label),
                                onClick = onClick,
                                variant = KomiButtonVariant.Tonal,
                            )
                        },
                    )
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun StarredSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    KomiTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        placeholder = stringResource(Res.string.search_repositories_hint),
        leadingIcon = Icons.Rounded.Search,
        clearable = true,
    )
}

@Composable
private fun EmptyStateContent(
    title: String,
    message: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    actionText: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    val colors = LocalPersonality.current.colors
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        KomiIcon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = colors.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(16.dp))

        KomiText(
            text = title,
            role = KomiTextRole.CardTitle,
            color = colors.onSurface,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(8.dp))

        KomiText(
            text = message,
            role = KomiTextRole.Body,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        if (actionText != null && onActionClick != null) {
            Spacer(modifier = Modifier.height(16.dp))

            KomiButton(
                onClick = onActionClick,
                label = actionText,
                variant = KomiButtonVariant.Primary,
            )
        }
    }
}

@Preview
@Composable
private fun PreviewStarred() {
    PersonalityPreview {
        StarredReposScreen(
            state =
                StarredReposState(
                    starredRepositories = persistentListOf(),
                    isAuthenticated = true,
                ),
            onAction = {},
        )
    }
}

@Composable
private fun NotInstallableHint(
    count: Int,
    notCheckedCount: Int,
    showingAll: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            if (count > 0) {
                KomiText(
                    text =
                        pluralStringResource(
                            if (showingAll) {
                                Res.plurals.starred_including_not_installable
                            } else {
                                Res.plurals.starred_hidden_not_installable
                            },
                            count,
                            count,
                        ),
                    role = KomiTextRole.Body,
                    color = colors.onSurfaceVariant,
                )
            }
            if (notCheckedCount > 0) {
                KomiText(
                    text = pluralStringResource(Res.plurals.starred_not_checked_count, notCheckedCount, notCheckedCount),
                    role = KomiTextRole.Body,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        KomiButton(
            onClick = onToggle,
            label =
                stringResource(
                    if (showingAll) Res.string.starred_installable_only else Res.string.starred_show_all,
                ),
            variant = KomiButtonVariant.Text,
            size = KomiButtonSize.Sm,
        )
    }
}
