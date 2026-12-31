package zed.rainxch.tweaks.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.domain.isAndroid
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.model.settings.AppLanguages
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.overlays.rememberKomiToastState
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.utils.PersonalityPreview
import zed.rainxch.core.presentation.utils.ObserveAsEvents
import zed.rainxch.core.presentation.utils.constrainedContentWidth
import zed.rainxch.core.presentation.utils.rememberNotificationPermissionRequester
import zed.rainxch.githubstore.core.presentation.res.*
import zed.rainxch.tweaks.presentation.components.ClearDownloadsDialog
import zed.rainxch.tweaks.presentation.components.LanguagePickerSheet
import zed.rainxch.tweaks.presentation.components.desktop.TweaksDesktopContent
import zed.rainxch.tweaks.presentation.components.sections.AppSection
import zed.rainxch.tweaks.presentation.components.sections.ConnectivitySection
import zed.rainxch.tweaks.presentation.components.sections.DiagnosticsSection
import zed.rainxch.tweaks.presentation.components.sections.InstallsSection
import zed.rainxch.tweaks.presentation.components.sections.LookAndFeelSection
import zed.rainxch.tweaks.presentation.components.sections.PrivacySection
import zed.rainxch.tweaks.presentation.components.shell.TweaksDecorSlot
import zed.rainxch.tweaks.presentation.components.shell.tweaksKicker
import zed.rainxch.tweaks.presentation.feedback.components.FeedbackBottomSheet
import zed.rainxch.tweaks.presentation.feedback.model.FeedbackChannel
import zed.rainxch.tweaks.presentation.res.Res as TweaksRes
import zed.rainxch.tweaks.presentation.res.tweaks_archive_destination_export_done
import zed.rainxch.tweaks.presentation.res.tweaks_archive_destination_export_failed

private fun TweaksAction.enablesBackgroundUpdates(): Boolean =
    when (this) {
        is TweaksAction.OnUpdateCheckEnabledToggled -> enabled
        is TweaksAction.OnAutoUpdateToggled -> enabled
        else -> false
    }

@Composable
fun TweaksRoot(
    onNavigateBack: () -> Unit,
    onNavigateToHostTokens: () -> Unit,
    onNavigateToMirrorPicker: () -> Unit,
    onNavigateToSkippedUpdates: () -> Unit,
    onNavigateToHiddenRepositories: () -> Unit,
    viewModel: TweaksViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val toastState = rememberKomiToastState()
    val coroutineScope = rememberCoroutineScope()
    val requestNotificationPermission = rememberNotificationPermissionRequester()
    val mobileScrollState = rememberScrollState()
    var connectivityOffsetY by remember { mutableIntStateOf(0) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onAction(TweaksAction.OnRefreshCacheSize)
        viewModel.onAction(TweaksAction.OnReevaluateBatteryOptimizationCard)
        viewModel.onAction(TweaksAction.OnRefreshDownloadDirectoryStatus)
    }

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            TweaksEvent.OnAppLanguageChangeRequiresRestart -> {
                coroutineScope.launch {
                    toastState.warning(
                        message = getString(Res.string.language_restart_required),
                        actionLabel = getString(Res.string.language_restart_action),
                        onAction = {
                            restartAppAfterLanguageChange()
                        },
                    )
                }
            }

            TweaksEvent.OnCacheCleared -> {
                coroutineScope.launch { toastState.info(getString(Res.string.downloads_cleared)) }
            }

            is TweaksEvent.OnCacheClearError -> {
                coroutineScope.launch { toastState.danger(event.message) }
            }

            TweaksEvent.OnProxySaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.proxy_saved)) }
            }

            is TweaksEvent.OnProxySaveError -> {
                coroutineScope.launch { toastState.danger(event.message) }
            }

            is TweaksEvent.OnProxyTestSuccess -> {
                coroutineScope.launch {
                    toastState.success(getString(Res.string.proxy_test_success, event.latencyMs))
                }
            }

            is TweaksEvent.OnProxyTestError -> {
                coroutineScope.launch { toastState.danger(event.message) }
            }

            is TweaksEvent.OnMasterProxyTestResult -> {
                coroutineScope.launch {
                    val latencies = listOf(event.searchMs, event.downloadMs, event.translationMs)
                    val parts =
                        latencies.map { ms ->
                            if (ms != null) {
                                getString(Res.string.proxy_test_probe_ok, ms)
                            } else {
                                getString(Res.string.proxy_test_probe_failed)
                            }
                        }
                    val message = getString(Res.string.proxy_test_master_result, parts[0], parts[1], parts[2])
                    when {
                        latencies.all { it != null } -> toastState.success(message)
                        latencies.all { it == null } -> toastState.danger(message)
                        else -> toastState.warning(message)
                    }
                }
            }

            TweaksEvent.OnSeenHistoryCleared -> {
                coroutineScope.launch { toastState.info(getString(Res.string.seen_history_cleared)) }
            }

            TweaksEvent.OnTranslationProviderSaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.translation_provider_saved)) }
            }

            TweaksEvent.OnYoudaoCredentialsSaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.translation_youdao_saved)) }
            }

            TweaksEvent.OnLibreTranslateCredentialsSaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.translation_libre_saved)) }
            }

            TweaksEvent.OnDeeplCredentialsSaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.translation_deepl_saved)) }
            }

            TweaksEvent.OnMicrosoftTranslatorCredentialsSaved -> {
                coroutineScope.launch { toastState.success(getString(Res.string.translation_microsoft_saved)) }
            }

            TweaksEvent.OnDiagnosticsShareFailed -> {
                coroutineScope.launch { toastState.danger(getString(Res.string.tweaks_diagnostics_share_error)) }
            }

            is TweaksEvent.OnArchiveExportFinished -> {
                coroutineScope.launch {
                    if (event.exported == event.total) {
                        toastState.success(
                            getString(
                                TweaksRes.string.tweaks_archive_destination_export_done,
                                event.exported,
                            ),
                        )
                    } else {
                        toastState.warning(
                            getString(Res.string.tweaks_archive_export_partial, event.exported, event.total),
                        )
                    }
                }
            }

            TweaksEvent.OnArchiveExportFailed -> {
                coroutineScope.launch {
                    toastState.danger(
                        getString(
                            TweaksRes.string.tweaks_archive_destination_export_failed,
                        ),
                    )
                }
            }

            TweaksEvent.OnScrollToConnectivity -> {
                if (!isDesktop()) {
                    coroutineScope.launch {
                        // The event can arrive before the first layout, when the offset is still 0.
                        val offsetY = snapshotFlow { connectivityOffsetY }.first { it > 0 }
                        mobileScrollState.animateScrollTo(offsetY)
                    }
                }
            }
        }
    }

    val currentLanguageLabel = state.selectedAppLanguage
        ?.let { tag -> AppLanguages.ALL.firstOrNull { it.tag == tag }?.displayName }
        ?: stringResource(Res.string.language_follow_system)

    if (isDesktop()) {
        KomiScaffold(
            toastState = toastState,
            grid = false,
            screentone = false
        ) { innerPadding ->
            TweaksDesktopContent(
                state = state,
                onAction = viewModel::onAction,
                personality = state.selectedPersonality,
                accent = state.selectedAccent,
                onPersonalitySelected = { viewModel.onAction(TweaksAction.OnPersonalitySelected(it)) },
                onAccentSelected = { viewModel.onAction(TweaksAction.OnAccentSelected(it)) },
                currentLanguageLabel = currentLanguageLabel,
                onOpenLanguage = { viewModel.onAction(TweaksAction.OnLanguagePickerOpen) },
                onOpenFeedback = { viewModel.onAction(TweaksAction.OnFeedbackClick) },
                onNavigateToMirrorPicker = onNavigateToMirrorPicker,
                onNavigateToHiddenRepositories = onNavigateToHiddenRepositories,
                onNavigateToHostTokens = onNavigateToHostTokens,
                onNavigateBack = onNavigateBack,
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
        }
    } else {
        KomiScaffold(
            topBar = {
                KomiTopBar(
                    title = stringResource(Res.string.tweaks_title),
                    titleAccent = tweaksKicker(TweaksDecorSlot.Settings),
                    onBack = onNavigateBack,
                )
            },
            toastState = toastState,
            grid = true,
            screentone = true,
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .constrainedContentWidth()
                        .fillMaxSize()
                        .verticalScroll(mobileScrollState)
                        .padding(horizontal = 16.dp)
                        .padding(top = 4.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LookAndFeelSection(
                        state = state,
                        onAction = viewModel::onAction,
                        personality = state.selectedPersonality,
                        accent = state.selectedAccent,
                        onPersonalitySelected = {
                            viewModel.onAction(TweaksAction.OnPersonalitySelected(it))
                        },
                        onAccentSelected = {
                            viewModel.onAction(TweaksAction.OnAccentSelected(it))
                        },
                        currentLanguageLabel = currentLanguageLabel,
                        onOpenLanguage = {
                            viewModel.onAction(TweaksAction.OnLanguagePickerOpen)
                        },
                    )
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned { coords ->
                                    connectivityOffsetY = coords.positionInParent().y.roundToInt()
                                },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ConnectivitySection(
                                state = state,
                                onAction = viewModel::onAction,
                                onNavigateToMirrorPicker = onNavigateToMirrorPicker,
                            )
                        }
                    }
                    if (isAndroid()) {
                        InstallsSection(
                            state = state,
                            onAction = { action ->
                                if (action.enablesBackgroundUpdates()) {
                                    requestNotificationPermission()
                                }
                                viewModel.onAction(action)
                            },
                            onNavigateToSkippedUpdates = onNavigateToSkippedUpdates,
                        )
                    }
                    PrivacySection(
                        state = state,
                        onAction = viewModel::onAction,
                        onNavigateToHiddenRepositories = onNavigateToHiddenRepositories,
                        onNavigateToHostTokens = onNavigateToHostTokens,
                    )
                    AppSection(onOpenFeedback = { viewModel.onAction(TweaksAction.OnFeedbackClick) })
                    if (isAndroid()) {
                        DiagnosticsSection()
                    }

                    tweaksKicker(TweaksDecorSlot.Footer)?.let { footer ->
                        KomiText(
                            text = footer,
                            role = KomiTextRole.Caption,
                            color = LocalPersonality.current.colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        )
                    }
                }
            }
        }
    }

    if (state.isClearDownloadsDialogVisible) {
        ClearDownloadsDialog(
            cacheSize = state.cacheSize,
            onDismissRequest = { viewModel.onAction(TweaksAction.OnClearDownloadsDismiss) },
            onConfirm = { viewModel.onAction(TweaksAction.OnClearDownloadsConfirm) },
        )
    }

    if (state.isLanguageSheetVisible) {
        LanguagePickerSheet(
            title = stringResource(Res.string.select_language),
            options = state.languagePickerOptions,
            selectedId = state.selectedAppLanguage,
            query = state.languageQuery,
            onQueryChange = { viewModel.onAction(TweaksAction.OnLanguageQueryChange(it)) },
            intro = stringResource(Res.string.tweaks_language_intro_body),
            onSelect = { viewModel.onAction(TweaksAction.OnAppLanguageSelected(it)) },
            onDismiss = { viewModel.onAction(TweaksAction.OnLanguagePickerDismiss) },
        )
    }

    if (state.isFeedbackSheetVisible) {
        FeedbackBottomSheet(
            onDismiss = { viewModel.onAction(TweaksAction.OnFeedbackDismiss) },
            onSent = { channel ->
                viewModel.onAction(TweaksAction.OnFeedbackDismiss)
                coroutineScope.launch {
                    val msg =
                        when (channel) {
                            FeedbackChannel.EMAIL -> getString(Res.string.feedback_send_success_email)
                            FeedbackChannel.GITHUB -> getString(Res.string.feedback_send_success_github)
                        }
                    toastState.success(msg)
                }
            },
            onError = {
                coroutineScope.launch {
                    toastState.danger(getString(Res.string.feedback_send_failed))
                }
            },
        )
    }
}

@Preview
@Composable
private fun TweaksRootPreview() {
    PersonalityPreview {
        Spacer(Modifier.height(0.dp))
    }
}
