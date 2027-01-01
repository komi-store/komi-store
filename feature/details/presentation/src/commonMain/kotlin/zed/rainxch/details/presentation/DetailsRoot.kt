package zed.rainxch.details.presentation

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import zed.rainxch.core.presentation.icons.rounded.LinkOff
import zed.rainxch.core.presentation.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import zed.rainxch.core.presentation.icons.rounded.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.model.error.RefreshError
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.update.VersionCoordinate
import zed.rainxch.core.domain.utils.applyThemeAwareImages
import zed.rainxch.core.presentation.icons.filled.Science
import zed.rainxch.core.presentation.components.GatewayAccessNoticeBanner
import zed.rainxch.core.presentation.components.markdown.MarkdownRenderBlock
import zed.rainxch.core.presentation.components.markdown.splitMarkdownIntoRenderBlocks
import zed.rainxch.core.presentation.model.toUi
import zed.rainxch.core.domain.utils.RepoIdCodec
import zed.rainxch.core.presentation.components.InstalledAppIcon
import zed.rainxch.core.presentation.components.ScrollbarContainer
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.buttons.KomiActionRow
import zed.rainxch.core.presentation.components.buttons.KomiActionRowItem
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.overlays.KomiDialog
import zed.rainxch.core.presentation.components.overlays.KomiToastState
import zed.rainxch.core.presentation.components.overlays.rememberKomiToastState
import zed.rainxch.core.presentation.components.refresh.KomiPullToRefresh
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.locals.LocalScrollbarEnabled
import zed.rainxch.core.presentation.personality.MangaPersonality
import zed.rainxch.core.presentation.personality.utils.KomiSeededTheme
import zed.rainxch.core.presentation.personality.utils.PersonalityPreview
import zed.rainxch.core.presentation.utils.ObserveAsEvents
import zed.rainxch.core.presentation.utils.rememberNotificationPermissionRequester
import zed.rainxch.core.presentation.utils.arrowKeyScroll
import zed.rainxch.core.presentation.utils.contentWidthCap
import zed.rainxch.core.presentation.utils.isPullToRefreshSupported
import zed.rainxch.core.presentation.utils.rememberIconSeedColor
import zed.rainxch.details.presentation.components.ApkInspectSheet
import zed.rainxch.details.presentation.components.PlatformHandoffSheet
import zed.rainxch.details.presentation.components.sections.about
import zed.rainxch.details.presentation.components.sections.deferredSections
import zed.rainxch.details.presentation.components.sections.detailsSkeleton
import zed.rainxch.details.presentation.components.sections.header
import zed.rainxch.details.presentation.components.sections.logs
import zed.rainxch.details.presentation.components.sections.releaseChannel
import zed.rainxch.details.presentation.components.sections.reviews
import zed.rainxch.details.presentation.components.sections.stats
import zed.rainxch.details.presentation.components.sections.whatsNew
import zed.rainxch.details.presentation.components.states.ErrorState
import zed.rainxch.githubstore.core.presentation.res.*
import zed.rainxch.details.presentation.res.Res as DetailsRes
import zed.rainxch.details.presentation.res.details_remove_from_library_dialog_confirm
import zed.rainxch.details.presentation.res.details_remove_from_library_dialog_title
import zed.rainxch.details.presentation.res.details_remove_from_library_menu
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

@Suppress("CyclomaticComplexMethod")
@Composable
fun DetailsRoot(
    onNavigateBack: () -> Unit,
    onNavigateToDeveloperProfile: (username: String) -> Unit,
    onOpenRepositoryInApp: (repoId: Long) -> Unit,
    onNavigateToAbout: (repoId: Long, owner: String, repo: String, sourceHost: String?, translateTo: String?) -> Unit,
    onNavigateToWhatsNew: (repoId: Long, owner: String, repo: String, sourceHost: String?) -> Unit,
    onNavigateToIssues: (owner: String, repo: String) -> Unit,
    onNavigateToSecurity: (owner: String, repo: String) -> Unit,
    onNavigateToMarkdownViewer: (url: String) -> Unit,
    onNavigateToReviews: (
        owner: String,
        repo: String,
        sourceHost: String?,
        openComposer: Boolean,
        composerRating: Int,
        version: String?,
        appLabel: String?,
    ) -> Unit,
    onNavigateToAuthentication: (() -> Unit)? = null,
    onOpenRoutingSettings: (() -> Unit)? = null,
    viewModel: DetailsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val toastState = rememberKomiToastState()
    val coroutineScope = rememberCoroutineScope()
    val requestNotificationPermission = rememberNotificationPermissionRequester()
    val uriHandler = LocalUriHandler.current

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            is DetailsEvent.OnOpenRepositoryInApp -> {
                onOpenRepositoryInApp(event.repositoryId)
            }

            is DetailsEvent.OnMessage -> {
                coroutineScope.launch {
                    toastState.show(event.message)
                }
            }

            is DetailsEvent.OnRemovedFromLibrary -> {
                coroutineScope.launch {
                    toastState.show(
                        message = event.message,
                        actionLabel = getString(Res.string.external_import_undo_action),
                        onAction = { viewModel.onAction(DetailsAction.OnUndoRemoveFromLibrary(event.removed)) },
                    )
                }
            }

            is DetailsEvent.OnRefreshError -> {
                coroutineScope.launch {
                    val seconds = event.retryAfterSeconds?.toInt() ?: 0
                    val text = when (event.kind) {
                        RefreshError.COOLDOWN -> getString(
                            Res.string.details_refresh_snackbar_cooldown,
                            seconds.coerceAtLeast(1),
                        )

                        RefreshError.BUDGET_EXHAUSTED -> getString(
                            Res.string.details_refresh_snackbar_budget_exhausted,
                            seconds.coerceAtLeast(1),
                        )

                        RefreshError.ARCHIVED -> getString(Res.string.details_refresh_snackbar_archived)
                        RefreshError.NOT_FOUND -> getString(Res.string.details_refresh_snackbar_not_found)
                        RefreshError.UPSTREAM -> getString(Res.string.details_refresh_snackbar_upstream)
                        RefreshError.GENERIC -> getString(Res.string.details_refresh_snackbar_generic)
                    }
                    toastState.show(text)
                }
            }
        }
    }

    // Classic takes the page's colors from the app's icon, sheets and dialogs included, unless the
    // user turned that off in the settings.
    val seed =
        if (!state.seedColorsEnabled || LocalPersonality.current is MangaPersonality) {
            null
        } else {
            rememberIconSeedColor(
                packageName = state.installedApp?.takeIf { it.isReallyInstalled() }?.packageName,
                imageUrl = state.userProfile?.avatarUrl ?: state.repository?.owner?.avatarUrl,
            )
        }
    KomiSeededTheme(seed = seed) {
        DetailsScreen(
            state = state,
            toastState = toastState,
            onNavigateToAuthentication = onNavigateToAuthentication,
            onOpenRoutingSettings = onOpenRoutingSettings,
            onAction = { action ->
                when (action) {
                    DetailsAction.OnNavigateBackClick -> {
                        onNavigateBack()
                    }

                    is DetailsAction.OpenDeveloperProfile -> {
                        val forgeOwnerUrl = state.repository?.let { RepoIdCodec.forgeOwnerUrlOf(it.id, it.htmlUrl) }
                        if (forgeOwnerUrl != null) {
                            val _ = runCatching { uriHandler.openUri(forgeOwnerUrl) }
                        } else {
                            onNavigateToDeveloperProfile(action.username)
                        }
                    }

                    is DetailsAction.OnMessage -> {
                        coroutineScope.launch {
                            toastState.show(getString(action.messageText))
                        }
                    }

                    DetailsAction.InstallPrimary,
                    DetailsAction.UpdateApp,
                    is DetailsAction.DownloadAsset,
                    is DetailsAction.OnDownloadForTransfer,
                    DetailsAction.ResumeDownload,
                    -> {
                        requestNotificationPermission()
                        viewModel.onAction(action)
                    }

                    else -> {
                        viewModel.onAction(action)
                    }
                }
            },
            onOpenInternalMarkdown = onNavigateToMarkdownViewer,
            onTranslateLanguage = state.repository?.let { repo ->
                { code ->
                    onNavigateToAbout(
                        repo.id,
                        repo.owner.login,
                        repo.name,
                        repo.sourceHost,
                        code,
                    )
                }
            },
            onReadMoreWhatsNew = state.repository?.let { repo ->
                {
                    onNavigateToWhatsNew(
                        repo.id,
                        repo.owner.login,
                        repo.name,
                        repo.sourceHost,
                    )
                }
            },
            onOpenIssues =
                state.repository
                    ?.takeIf { repo ->
                        repo.sourceHost == null && repo.hasIssues && (state.stats?.hasIssues ?: true)
                    }?.let { repo ->
                        { onNavigateToIssues(repo.owner.login, repo.name) }
                    },
            onOpenSecurity = state.repository?.takeIf { it.sourceHost == null }?.let { repo ->
                { onNavigateToSecurity(repo.owner.login, repo.name) }
            },
            onOpenReviews = state.repository?.let { repo ->
                { composerRating ->
                    onNavigateToReviews(
                        repo.owner.login,
                        repo.name,
                        repo.sourceHost,
                        composerRating != null,
                        composerRating ?: 0,
                        state.installedApp?.installedVersion ?: state.selectedRelease?.tagName,
                        state.selectedAppLabel,
                    )
                }
            },
        )

        state.handoff?.let { handoff ->
            PlatformHandoffSheet(handoff = handoff, onAction = viewModel::onAction)
        }

        state.downgradeWarning?.let { warning ->
            KomiDialog(
                onDismissRequest = {
                    viewModel.onAction(DetailsAction.OnDismissDowngradeWarning)
                },
                title = {
                    KomiText(
                        text = stringResource(Res.string.downgrade_warning_title),
                        role = KomiTextRole.CardTitle,
                    )
                },
                text = {
                    val personality = LocalPersonality.current
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val targetName =
                            state.installedApps.firstOrNull { it.packageName == warning.packageName }
                                ?.appName
                                ?: warning.packageName
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            InstalledAppIcon(
                                packageName = warning.packageName,
                                appName = targetName,
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(personality.shape.cornerSmall)),
                            )
                            Column {
                                KomiText(
                                    text = targetName,
                                    role = KomiTextRole.ItemTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                KomiText(
                                    text = warning.packageName,
                                    role = KomiTextRole.Caption,
                                    color = personality.colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        KomiText(
                            text =
                                stringResource(
                                    Res.string.downgrade_warning_message,
                                    warning.targetVersion,
                                    warning.currentVersion,
                                ),
                            role = KomiTextRole.Body,
                        )
                        KomiText(
                            text =
                                stringResource(
                                    Res.string.downgrade_warning_uninstall_note,
                                    warning.currentVersion,
                                ),
                            role = KomiTextRole.Body,
                            color = personality.colors.error,
                        )
                    }
                },
                confirmButton = {
                    val personality = LocalPersonality.current
                    val dialogSurfaceIsDark = personality.colors.surfaceContainerHigh.luminance() < 0.5f
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        KomiButton(
                            onClick = {
                                viewModel.onAction(DetailsAction.OnDismissDowngradeWarning)
                            },
                            label = stringResource(Res.string.cancel),
                            variant = KomiButtonVariant.Text,
                            size = KomiButtonSize.Sm,
                            containerColor = Color.Transparent,
                            contentColor =
                                if (dialogSurfaceIsDark) {
                                    Color(0xFFBCBCBC)
                                } else {
                                    Color(0xFF747474)
                                },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KomiButton(
                                onClick = {
                                    viewModel.onAction(DetailsAction.OnConfirmDowngradeUninstall)
                                },
                                label = stringResource(Res.string.uninstall_first),
                                variant = KomiButtonVariant.Text,
                                size = KomiButtonSize.Sm,
                                containerColor = Color.Transparent,
                                contentColor = personality.colors.error,
                            )
                            KomiButton(
                                onClick = {
                                    viewModel.onAction(DetailsAction.OnConfirmDowngradeInstall)
                                },
                                label = stringResource(Res.string.install_anyway),
                                variant = KomiButtonVariant.Text,
                                size = KomiButtonSize.Sm,
                                containerColor = Color.Transparent,
                                contentColor =
                                    if (dialogSurfaceIsDark) {
                                        Color(0xFFB6C4FF)
                                    } else {
                                        Color(0xFF3B5BDB)
                                    },
                            )
                        }
                    }
                },
            )
        }

        state.signingKeyWarning?.let { warning ->
            KomiDialog(
                onDismissRequest = {
                    viewModel.onAction(DetailsAction.OnDismissSigningKeyWarning)
                },
                title = {
                    KomiText(
                        text = stringResource(Res.string.signing_key_changed_title),
                        role = KomiTextRole.CardTitle,
                    )
                },
                text = {
                    KomiText(
                        text =
                            stringResource(
                                Res.string.signing_key_changed_message,
                                warning.expectedFingerprint.take(19),
                                warning.actualFingerprint.take(19),
                            ),
                        role = KomiTextRole.Body,
                    )
                },
                confirmButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnOverrideSigningKeyWarning)
                        },
                        label = stringResource(Res.string.install_anyway),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
                dismissButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnDismissSigningKeyWarning)
                        },
                        label = stringResource(Res.string.cancel),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
            )
        }

        if (state.showUninstallConfirmation) {
            val appName = state.installedApp?.appName ?: ""
            KomiDialog(
                onDismissRequest = {
                    viewModel.onAction(DetailsAction.OnDismissUninstallConfirmation)
                },
                title = {
                    KomiText(
                        text = stringResource(Res.string.confirm_uninstall_title),
                        role = KomiTextRole.CardTitle,
                    )
                },
                text = {
                    KomiText(
                        text = stringResource(Res.string.confirm_uninstall_message, appName),
                        role = KomiTextRole.Body,
                    )
                },
                confirmButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnConfirmUninstall)
                        },
                        label = stringResource(Res.string.uninstall),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
                dismissButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnDismissUninstallConfirmation)
                        },
                        label = stringResource(Res.string.cancel),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
            )
        }

        if (state.showUnlinkConfirmation) {
            val appName = state.installedApp?.appName ?: ""
            KomiDialog(
                onDismissRequest = {
                    viewModel.onAction(DetailsAction.OnDismissUnlinkConfirmation)
                },
                title = {
                    KomiText(
          text = stringResource(DetailsRes.string.details_remove_from_library_dialog_title),
                        role = KomiTextRole.CardTitle,
                    )
                },
                text = {
                    KomiText(
                        text = stringResource(
                            Res.string.remove_from_library_message,
                            appName
                        ),
                        role = KomiTextRole.Body,
                    )
                },
                confirmButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnConfirmUnlinkExternalApp)
                        },
          label = stringResource(DetailsRes.string.details_remove_from_library_dialog_confirm),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
                dismissButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OnDismissUnlinkConfirmation)
                        },
                        label = stringResource(Res.string.cancel),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
            )
        }

        if (state.showExternalInstallerPrompt) {
            KomiDialog(
                onDismissRequest = {
                    viewModel.onAction(DetailsAction.DismissExternalInstallerPrompt)
                },
                title = {
                    KomiText(
                        text = stringResource(Res.string.install_permission_unavailable),
                        role = KomiTextRole.CardTitle,
                    )
                },
                text = {
                    KomiText(
                        text = stringResource(Res.string.install_permission_blocked_message),
                        role = KomiTextRole.Body,
                    )
                },
                confirmButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.OpenWithExternalInstaller)
                        },
                        label = stringResource(Res.string.open_with_external_installer),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
                dismissButton = {
                    KomiButton(
                        onClick = {
                            viewModel.onAction(DetailsAction.DismissExternalInstallerPrompt)
                        },
                        label = stringResource(Res.string.dismiss),
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                    )
                },
            )
        }

        if (state.isApkInspectSheetVisible) {
            ApkInspectSheet(
                inspection = state.apkInspection,
                isLoading = state.isApkInspectLoading,
                onDismiss = { viewModel.onAction(DetailsAction.OnDismissApkInspect) },
            )
        }
    }
}

@Suppress("CyclomaticComplexMethod")
@Composable
fun DetailsScreen(
    state: DetailsState,
    onAction: (DetailsAction) -> Unit,
    toastState: KomiToastState,
    onTranslateLanguage: ((String) -> Unit)? = null,
    onReadMoreWhatsNew: (() -> Unit)? = null,
    onOpenIssues: (() -> Unit)? = null,
    onOpenSecurity: (() -> Unit)? = null,
    onOpenReviews: ((composerRating: Int?) -> Unit)? = null,
    onNavigateToAuthentication: (() -> Unit)? = null,
    onOpenRoutingSettings: (() -> Unit)? = null,
    onOpenInternalMarkdown: ((String) -> Unit)? = null,
) {
    KomiScaffold(
        topBar = {
            KomiTopBar(
                title = "",
                onBack = { onAction(DetailsAction.OnNavigateBackClick) },
                actions = if (state.repository != null) {
                    { DetailsActions(state = state, onAction = onAction) }
                } else {
                    null
                },
            )
        },
        toastState = toastState
    ) { innerPadding ->
        if (state.repository == null && state.accessNotice != null) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                GatewayAccessNoticeBanner(
                    notice = state.accessNotice.toUi(),
                    onSignInClick = onNavigateToAuthentication,
                    onRetryClick = { onAction(DetailsAction.Retry) },
                    onOpenRoutingSettingsClick = onOpenRoutingSettings,
                    modifier = Modifier.widthIn(max = 480.dp),
                )
            }

            return@KomiScaffold
        }

        if (state.errorMessage != null) {
            ErrorState(state.errorKind, state.errorMessage, onAction)

            return@KomiScaffold
        }

        val density = LocalDensity.current
        var containerHeightDp by remember { mutableStateOf(0.dp) }
        val collapsedSectionHeight = containerHeightDp * 0.4f
        val listState = rememberLazyListState()
        val isScrollbarEnabled = LocalScrollbarEnabled.current
        val contentWidthDp = contentWidthCap()
        val pullEnabled = remember { isPullToRefreshSupported() }
        val isDark = LocalPersonality.current.colors.isDark
        var readmeBlocks by remember(state.readmeMarkdown, isDark) {
            mutableStateOf<ImmutableList<MarkdownRenderBlock>?>(null)
        }
        LaunchedEffect(state.readmeMarkdown, isDark) {
            val raw = state.readmeMarkdown
            readmeBlocks =
                if (raw.isNullOrBlank()) {
                    null
                } else {
                    withContext(Dispatchers.Default) {
                        val themed = applyThemeAwareImages(raw, isDark = isDark)
                        splitMarkdownIntoRenderBlocks(themed)
                    }
                }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size ->

                    val newHeight = with(density) { size.height.toDp() }
                    if (newHeight != containerHeightDp) containerHeightDp = newHeight
                },
            contentAlignment = Alignment.Center,
        ) {
            // The wheel over the empty side margins. It sits behind the list and not around it, so
            // the list never gets a second handler for its own wheel input.
            if (isDesktop()) {
                Box(
                    modifier =
                        Modifier
                            .matchParentSize()
                            .scrollable(
                                state = listState,
                                orientation = Orientation.Vertical,
                                reverseDirection = true,
                            ),
                )
            }

            ScrollbarContainer(
                listState = listState,
                enabled = isScrollbarEnabled,
                modifier =
                    Modifier
                        .fillMaxHeight()
                        .widthIn(max = contentWidthDp)
                        .fillMaxWidth(),
            ) {
                val listModifier =
                    Modifier
                        .fillMaxHeight()
                        .widthIn(max = contentWidthDp)
                        .fillMaxWidth()
                        .arrowKeyScroll(listState, autoFocus = true)
                        .onPreviewKeyEvent { event ->
                            if (event.isRefreshShortcut()) {
                                onAction(DetailsAction.Refresh)
                                true
                            } else {
                                false
                            }
                        }.padding(innerPadding)

                PullToRefreshHost(
                    enabled = pullEnabled,
                    isRefreshing = state.isRefreshing,
                    onRefresh = { onAction(DetailsAction.Refresh) },
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = listModifier,
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        if (state.repository == null) {
                            detailsSkeleton()
                        } else {
                            state.accessNotice?.let { notice ->
                                item(key = "gateway_access_notice") {
                                    GatewayAccessNoticeBanner(
                                        notice = notice.toUi(),
                                        onSignInClick = onNavigateToAuthentication,
                                        onRetryClick = { onAction(DetailsAction.Refresh) },
                                        onOpenRoutingSettingsClick = onOpenRoutingSettings,
                                    )
                                }
                            }

                            header(
                                state = state,
                                onAction = onAction,
                            )

                            if (state.sectionsLoad.showsCard) {
                                deferredSections(
                                    load = state.sectionsLoad,
                                    onLoad = { onAction(DetailsAction.LoadDeferredSections) },
                                )
                            }

                            state.stats?.let { stats ->
                                stats(
                                    repoStats = stats,
                                    onOpenIssues = onOpenIssues,
                                    onOpenSecurity = onOpenSecurity,
                                )
                            }

                            releaseChannel(
                                state = state,
                                onAction = onAction,
                            )

                            state.selectedRelease?.let { release ->
                                whatsNew(
                                    release = release,
                                    isExpanded = state.isWhatsNewExpanded,
                                    onToggleExpanded = { onAction(DetailsAction.ToggleWhatsNewExpanded) },
                                    collapsedHeight = collapsedSectionHeight,
                                    measuredHeightPx = state.whatsNewMeasuredHeightPx,
                                    onMeasured = { onAction(DetailsAction.OnWhatsNewMeasured(it)) },
                                    onReadMore = onReadMoreWhatsNew,
                                )
                            }

                            if (onOpenReviews != null) {
                                state.reviewSummary?.let { summary ->
                                    reviews(
                                        summary = summary,
                                        topReviews = state.topReviews,
                                        canWrite = !state.isCurrentUserOwner,
                                        onRate = { rating -> onOpenReviews(rating) },
                                        onSeeAll = { onOpenReviews(null) },
                                    )
                                }
                            }

                            state.readmeMarkdown?.let { rawReadme ->
                                about(
                                    readmeBlocks = readmeBlocks,
                                    readmeLanguage = state.readmeLanguage,
                                    readmeKey = rawReadme,
                                    targetLanguageCode = state.readmeTranslationTarget,
                                    onTranslateLanguage = onTranslateLanguage,
                                    onOpenInternalMarkdown = onOpenInternalMarkdown,
                                )
                            }

                            if (state.installLogs.isNotEmpty()) {
                                logs(state)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun KeyEvent.isRefreshShortcut(): Boolean =
    type == KeyEventType.KeyDown && (isMetaPressed || isCtrlPressed) && key == Key.R

@Composable
private fun PullToRefreshHost(
    enabled: Boolean,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (enabled) {
        KomiPullToRefresh(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            content()
        }
    } else {
        content()
    }
}

@Composable
private fun DetailsActions(
    state: DetailsState,
    onAction: (DetailsAction) -> Unit,
) {
    val cooldownUntilMs = state.refreshCooldownUntilEpochMs
    var nowMs by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }

    LaunchedEffect(cooldownUntilMs) {
        if (cooldownUntilMs == null) return@LaunchedEffect
        while (Clock.System.now().toEpochMilliseconds() < cooldownUntilMs) {
            nowMs = Clock.System.now().toEpochMilliseconds()
            delay(500L.milliseconds)
        }
        nowMs = Clock.System.now().toEpochMilliseconds()
    }

    val cooldownSeconds = cooldownUntilMs?.let { until ->
        ((until - nowMs + 999) / 1000).coerceAtLeast(0L).toInt()
    } ?: 0
    val cooldownActive = cooldownSeconds > 0
    val refreshDisabled = cooldownActive || state.isRefreshing

    val refreshLabel =
        if (cooldownActive) {
            stringResource(Res.string.details_refresh_cooldown, cooldownSeconds)
        } else {
            stringResource(Res.string.details_refresh)
        }
    val items = buildDetailsActionItems(state, onAction, refreshLabel, refreshDisabled)
    KomiActionRow(items = items, maxVisible = 1)
}

@Composable
private fun buildDetailsActionItems(
    state: DetailsState,
    onAction: (DetailsAction) -> Unit,
    refreshLabel: String,
    refreshDisabled: Boolean,
): ImmutableList<KomiActionRowItem> {
    val openLabel = stringResource(Res.string.open_repository)
    val starLabel = stringResource(
        if (state.isStarred) Res.string.repository_starred else Res.string.repository_not_starred,
    )
    val favouriteLabel = stringResource(
        if (state.isFavourite) Res.string.remove_from_favourites else Res.string.add_to_favourites,
    )
    val shareLabel = stringResource(Res.string.share_repository)
    val installedApp = state.installedApp
    return buildList {
        add(
            KomiActionRowItem(
                icon = Icons.Rounded.OpenInBrowser,
                title = openLabel,
                onClick = { onAction(DetailsAction.OpenRepoInBrowser) },
            ),
        )
        if (state.repository?.supportsGitHubStars == true) {
            add(
                KomiActionRowItem(
                    icon = if (state.isStarred) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    title = starLabel,
                    onClick = { onAction(DetailsAction.OnToggleStar) },
                ),
            )
        }
        add(
            KomiActionRowItem(
                icon = if (state.isFavourite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                title = favouriteLabel,
                onClick = { onAction(DetailsAction.OnToggleFavorite) },
            ),
        )
        if (state.repository?.htmlUrl != null) {
            add(
                KomiActionRowItem(
                    icon = Icons.Rounded.Share,
                    title = shareLabel,
                    onClick = { onAction(DetailsAction.OnShareClick) },
                ),
            )
        }
        add(
            KomiActionRowItem(
                icon = Icons.Rounded.Refresh,
                title = refreshLabel,
                onClick = { onAction(DetailsAction.Refresh) },
                enabled = !refreshDisabled,
            ),
        )
        if (installedApp != null && installedApp.isReallyInstalled()) {
            addAll(buildInstalledAppActionItems(installedApp, onAction))
        }
    }.toImmutableList()
}

@Composable
private fun buildInstalledAppActionItems(
    installedApp: zed.rainxch.core.domain.model.installation.InstalledApp,
    onAction: (DetailsAction) -> Unit,
): List<KomiActionRowItem> =
    buildList {
        val preReleaseLabel = stringResource(Res.string.pre_release_badge)
        val preReleaseOnLabel = stringResource(Res.string.apps_menu_item_active, preReleaseLabel)
        add(
            KomiActionRowItem(
                icon = Icons.Default.Science,
                title = if (installedApp.includePreReleases) preReleaseOnLabel else preReleaseLabel,
                onClick = { onAction(DetailsAction.ToggleIncludeBetas) },
            ),
        )
        val isRollingSlot =
            VersionCoordinate.classify(installedApp.installedVersion).isMutableRollingSlot ||
                installedApp.latestVersion?.let { VersionCoordinate.classify(it).isMutableRollingSlot } == true
        if (!isRollingSlot) {
            val detectLabel = stringResource(Res.string.apps_detect_rebuilds_in_release)
            val detectOnLabel = stringResource(Res.string.apps_menu_item_active, detectLabel)
            add(
                KomiActionRowItem(
                    icon = Icons.Rounded.Refresh,
                    title = if (installedApp.detectAssetRebuildsInRelease) detectOnLabel else detectLabel,
                    onClick = { onAction(DetailsAction.ToggleDetectAssetRebuilds) },
                ),
            )
        }
        add(
            KomiActionRowItem(
                icon = Icons.Rounded.LinkOff,
                title = stringResource(DetailsRes.string.details_remove_from_library_menu),
                onClick = { onAction(DetailsAction.OnUnlinkExternalApp) },
            ),
        )
    }

@Preview
@Composable
private fun Preview() {
    PersonalityPreview {
        DetailsScreen(
            state =
                DetailsState(
                    isLoading = false,
                ),
            onAction = {},
            toastState = KomiToastState(),
        )
    }
}
