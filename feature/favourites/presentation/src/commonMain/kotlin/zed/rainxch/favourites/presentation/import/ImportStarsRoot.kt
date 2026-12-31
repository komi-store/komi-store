package zed.rainxch.favourites.presentation.import

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import zed.rainxch.core.presentation.components.GitHubStoreImage
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.bars.KomiTopBarSize
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.inputs.KomiTextField
import zed.rainxch.core.presentation.components.progress.KomiCircularProgress
import zed.rainxch.core.presentation.components.progress.KomiLinearProgress
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.ObserveAsEvents
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cancel
import zed.rainxch.githubstore.core.presentation.res.import_stars_add
import zed.rainxch.githubstore.core.presentation.res.import_stars_add_all
import zed.rainxch.githubstore.core.presentation.res.import_stars_add_all_apps
import zed.rainxch.githubstore.core.presentation.res.import_stars_add_all_progress
import zed.rainxch.githubstore.core.presentation.res.import_stars_added
import zed.rainxch.githubstore.core.presentation.res.import_stars_button
import zed.rainxch.githubstore.core.presentation.res.import_stars_empty
import zed.rainxch.githubstore.core.presentation.res.import_stars_has_app
import zed.rainxch.githubstore.core.presentation.res.import_stars_header_count
import zed.rainxch.githubstore.core.presentation.res.import_stars_hint
import zed.rainxch.githubstore.core.presentation.res.import_stars_no_app
import zed.rainxch.githubstore.core.presentation.res.import_stars_no_match
import zed.rainxch.githubstore.core.presentation.res.import_stars_search_hint
import zed.rainxch.githubstore.core.presentation.res.import_stars_subtitle
import zed.rainxch.githubstore.core.presentation.res.import_stars_title
import zed.rainxch.githubstore.core.presentation.res.retry
import zed.rainxch.githubstore.core.presentation.res.sign_in_with_github
import zed.rainxch.githubstore.core.presentation.res.starred_not_checked
import zed.rainxch.githubstore.core.presentation.res.starred_picker_rate_limited
import zed.rainxch.githubstore.core.presentation.res.starred_picker_resume
import zed.rainxch.favourites.presentation.res.Res as FavouritesRes
import zed.rainxch.favourites.presentation.res.import_stars_load_more
import zed.rainxch.githubstore.core.presentation.res.import_stars_try_another

@Composable
fun ImportStarsRoot(
    viewModel: ImportStarsViewModel = koinViewModel(),
    onNavigateBack: () -> Unit,
    onNavigateToAuthentication: () -> Unit = {},
    onNavigateToDetails: (repoId: Long, owner: String, repo: String) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            ImportStarsEvent.NavigateBack -> onNavigateBack()
            ImportStarsEvent.NavigateToAuthentication -> onNavigateToAuthentication()
            is ImportStarsEvent.NavigateToDetails -> {
                onNavigateToDetails(event.repoId, event.owner, event.repo)
            }
        }
    }

    ImportStarsScreen(state = state, onAction = viewModel::onAction)
}

@Composable
private fun ImportStarsScreen(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    KomiScaffold(
        topBar = {
            KomiTopBar(
                title = stringResource(Res.string.import_stars_title),
                size = KomiTopBarSize.Compact,
                onBack = { onAction(ImportStarsAction.OnNavigateBack) },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (state.phase) {
                ImportStarsState.Phase.UsernameInput -> UsernameInputPanel(
                    state = state,
                    onAction = onAction,
                )

                ImportStarsState.Phase.Results -> ResultsPanel(
                    state = state,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
private fun UsernameInputPanel(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    val colors = LocalPersonality.current.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        KomiText(
            text = stringResource(Res.string.import_stars_subtitle),
            role = KomiTextRole.Body,
            color = colors.onSurfaceVariant,
        )

        if (!state.isAuthenticated) {
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnSignInClick) },
                label = stringResource(Res.string.sign_in_with_github),
                variant = KomiButtonVariant.Primary,
                size = KomiButtonSize.Md,
                modifier = Modifier.fillMaxWidth(),
            )
            return
        }

        KomiTextField(
            value = state.usernameQuery,
            onValueChange = { onAction(ImportStarsAction.OnUsernameQueryChange(it)) },
            modifier = Modifier.fillMaxWidth(),
            placeholder = stringResource(Res.string.import_stars_hint),
        )

        if (state.errorMessage != null) {
            KomiText(
                text = state.errorMessage,
                role = KomiTextRole.Body,
                color = colors.error,
            )
        }

        KomiButton(
            onClick = { onAction(ImportStarsAction.OnImportClick) },
            label = stringResource(Res.string.import_stars_button),
            variant = KomiButtonVariant.Primary,
            size = KomiButtonSize.Md,
            modifier = Modifier.fillMaxWidth(),
            loading = state.isImporting,
            enabled = state.usernameQuery.trim().isNotEmpty() && !state.isImporting,
        )
    }
}

@Composable
private fun ResultsPanel(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    val colors = LocalPersonality.current.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KomiText(
                text = stringResource(
                    resource = Res.string.import_stars_header_count,
                    state.importedUsername ?: "",
                    state.totalCount ?: state.candidates.size,
                ),
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnResetImport) },
                label = stringResource(Res.string.import_stars_try_another),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
            )
        }

        Spacer(Modifier.height(8.dp))
        KomiTextField(
            value = state.searchQuery,
            onValueChange = { onAction(ImportStarsAction.OnSearchChange(it)) },
            modifier = Modifier.fillMaxWidth(),
            placeholder = stringResource(Res.string.import_stars_search_hint),
            leadingIcon = Icons.Rounded.Search,
            onClear = { onAction(ImportStarsAction.OnClearSearch) },
        )

        if (state.isBulkAdding || state.isAddAllPaused) {
            Spacer(Modifier.height(12.dp))
            AddAllProgress(state = state, onAction = onAction)
        } else if (state.pendingCount > 0 || state.hasMore) {
            Spacer(Modifier.height(12.dp))
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnAddAll) },
                label = if (state.hasMore) {
                    stringResource(Res.string.import_stars_add_all_apps)
                } else {
                    stringResource(Res.string.import_stars_add_all, state.pendingCount)
                },
                variant = KomiButtonVariant.Tonal,
                size = KomiButtonSize.Md,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (state.rateLimited && state.hasMore) {
            Spacer(Modifier.height(6.dp))
            StoppedRow(
                message = stringResource(Res.string.starred_picker_rate_limited),
                actionLabel = stringResource(Res.string.starred_picker_resume),
                onClick = {
                    onAction(if (state.isAddAllPaused) ImportStarsAction.OnAddAll else ImportStarsAction.OnLoadMore)
                },
            )
        } else if (state.isAddAllPaused && state.loadMoreErrorMessage != null) {
            Spacer(Modifier.height(6.dp))
            StoppedRow(
                message = state.loadMoreErrorMessage,
                actionLabel = stringResource(Res.string.retry),
                onClick = { onAction(ImportStarsAction.OnAddAll) },
            )
        }

        Spacer(Modifier.height(8.dp))
        if (state.filteredCandidates.isEmpty()) {
            EmptyResults(state = state, onAction = onAction)
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items = state.filteredCandidates.distinctBy { it.repoId }, key = { it.repoId }) { candidate ->
                    CandidateRow(
                        candidate = candidate,
                        onClick = { onAction(ImportStarsAction.OnCandidateClick(candidate)) },
                        onToggle = { onAction(ImportStarsAction.OnToggleFavourite(candidate)) },
                    )
                }
                item(key = "load_more") {
                    LoadMoreFooter(state = state, onAction = onAction)
                }
            }
        }
    }
}

@Composable
private fun EmptyResults(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        KomiText(
            text = if (state.candidates.isEmpty()) {
                stringResource(
                    resource = Res.string.import_stars_empty,
                    state.importedUsername ?: ""
                )
            } else {
                stringResource(Res.string.import_stars_no_match)
            },
            role = KomiTextRole.Body,
            color = LocalPersonality.current.colors.onSurfaceVariant,
        )
        LoadMoreFooter(state = state, onAction = onAction)
    }
}

@Composable
private fun AddAllProgress(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    val checked = state.candidates.size
    val total = maxOf(state.totalCount ?: 0, checked)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            KomiText(
                text = stringResource(
                    resource = Res.string.import_stars_add_all_progress,
                    state.bulkAddedCount,
                    checked,
                    total,
                ),
                role = KomiTextRole.Body,
                color = LocalPersonality.current.colors.onSurfaceVariant,
            )
            KomiLinearProgress(
                progress = { if (total == 0) 0f else checked / total.toFloat() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.isBulkAdding) {
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnCancelAddAll) },
                label = stringResource(Res.string.cancel),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
            )
        }
    }
}

@Composable
private fun StoppedRow(
    message: String,
    actionLabel: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        KomiText(
            text = message,
            role = KomiTextRole.Caption,
            color = LocalPersonality.current.colors.error,
            modifier = Modifier.weight(1f),
        )
        KomiButton(
            onClick = onClick,
            label = actionLabel,
            variant = KomiButtonVariant.Text,
            size = KomiButtonSize.Sm,
        )
    }
}

@Composable
private fun LoadMoreFooter(
    state: ImportStarsState,
    onAction: (ImportStarsAction) -> Unit,
) {
    // While these are true, the row above the list says what happens and how to go on.
    if (state.isBulkAdding || state.isAddAllPaused || state.rateLimited) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.isLoadingMore) {
            KomiCircularProgress(modifier = Modifier.size(24.dp))
        } else if (state.loadMoreErrorMessage != null) {
            KomiText(
                text = state.loadMoreErrorMessage,
                role = KomiTextRole.Body,
                color = LocalPersonality.current.colors.error,
                textAlign = TextAlign.Center,
            )
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnLoadMore) },
                label = stringResource(Res.string.retry),
                variant = KomiButtonVariant.Text,
                size = KomiButtonSize.Sm,
            )
        } else if (state.hasMore) {
            KomiButton(
                onClick = { onAction(ImportStarsAction.OnLoadMore) },
                label = stringResource(FavouritesRes.string.import_stars_load_more),
                variant = KomiButtonVariant.Tonal,
                size = KomiButtonSize.Sm,
            )
        }
    }
}

@Composable
private fun CandidateRow(
    candidate: ImportCandidateUi,
    onClick: () -> Unit,
    onToggle: () -> Unit,
) {
    val colors = LocalPersonality.current.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GitHubStoreImage(
            imageModel = { candidate.ownerAvatarUrl },
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(LocalPersonality.current.shape.cornerSmall)),
        )

        Column(modifier = Modifier.weight(1f)) {
            KomiText(
                text = "${candidate.owner}/${candidate.name}",
                role = KomiTextRole.CardTitle,
                color = colors.onBackground,
            )

            if (!candidate.description.isNullOrBlank()) {
                KomiText(
                    text = candidate.description,
                    role = KomiTextRole.Body,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                )
            }

            KomiText(
                text = stringResource(
                    when {
                        candidate.hasApp -> Res.string.import_stars_has_app
                        candidate.isReleaseChecked -> Res.string.import_stars_no_app
                        else -> Res.string.starred_not_checked
                    },
                ),
                role = KomiTextRole.Caption,
                color = if (candidate.hasApp) colors.primary else colors.onSurfaceVariant,
            )
        }

        KomiIcon(
            imageVector = if (candidate.isAlreadyFavourited) {
                Icons.Filled.Favorite
            } else {
                Icons.Outlined.FavoriteBorder
            },
            contentDescription = stringResource(
                if (candidate.isAlreadyFavourited) {
                    Res.string.import_stars_added
                } else {
                    Res.string.import_stars_add
                },
            ),
            tint = if (candidate.isAlreadyFavourited) {
                colors.primary
            } else {
                colors.onSurfaceVariant
            },
            modifier = Modifier.clickable(onClick = onToggle),
        )
    }
}
