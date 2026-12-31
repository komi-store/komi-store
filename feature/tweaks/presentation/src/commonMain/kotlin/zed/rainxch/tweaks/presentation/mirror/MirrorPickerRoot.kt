package zed.rainxch.tweaks.presentation.mirror

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import zed.rainxch.core.presentation.icons.filled.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.buttons.KomiIconButton
import zed.rainxch.core.presentation.components.buttons.KomiSegmented
import zed.rainxch.core.presentation.components.buttons.KomiSegmentedItem
import zed.rainxch.core.presentation.components.inputs.KomiCheckbox
import zed.rainxch.core.presentation.components.inputs.KomiRadioButton
import zed.rainxch.core.presentation.components.inputs.KomiSwitch
import zed.rainxch.core.presentation.components.overlays.rememberKomiToastState
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.ObserveAsEvents
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_configured
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_dialog_title
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_label
import zed.rainxch.githubstore.core.presentation.res.mirror_custom_not_configured
import zed.rainxch.githubstore.core.presentation.res.mirror_fastest_chosen
import zed.rainxch.githubstore.core.presentation.res.mirror_latency_local
import zed.rainxch.githubstore.core.presentation.res.mirror_measure_active
import zed.rainxch.githubstore.core.presentation.res.mirror_measure_active_sub
import zed.rainxch.githubstore.core.presentation.res.mirror_measure_latency
import zed.rainxch.githubstore.core.presentation.res.mirror_measuring
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_auto_pool
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_auto_pool_desc
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_direct_only
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_direct_only_desc
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_pinned_single
import zed.rainxch.githubstore.core.presentation.res.mirror_mode_pinned_single_desc
import zed.rainxch.githubstore.core.presentation.res.mirror_no_mirror_responded
import zed.rainxch.githubstore.core.presentation.res.mirror_open_connectivity_settings
import zed.rainxch.githubstore.core.presentation.res.mirror_pick_fastest
import zed.rainxch.githubstore.core.presentation.res.mirror_pick_fastest_sub
import zed.rainxch.githubstore.core.presentation.res.mirror_picker_title
import zed.rainxch.githubstore.core.presentation.res.mirror_pinned_choose_hint
import zed.rainxch.githubstore.core.presentation.res.mirror_pinned_only_this_mirror
import zed.rainxch.githubstore.core.presentation.res.mirror_pinned_only_this_mirror_desc
import zed.rainxch.githubstore.core.presentation.res.mirror_pool_min_release_hint
import zed.rainxch.githubstore.core.presentation.res.mirror_raw_only_badge
import zed.rainxch.githubstore.core.presentation.res.mirror_raw_only_pinned_hint
import zed.rainxch.githubstore.core.presentation.res.mirror_removed_toast
import zed.rainxch.githubstore.core.presentation.res.mirror_section_community
import zed.rainxch.githubstore.core.presentation.res.mirror_section_official
import zed.rainxch.githubstore.core.presentation.res.mirror_status_degraded
import zed.rainxch.githubstore.core.presentation.res.mirror_status_down
import zed.rainxch.githubstore.core.presentation.res.mirror_status_ok
import zed.rainxch.githubstore.core.presentation.res.mirror_status_unknown
import zed.rainxch.githubstore.core.presentation.res.mirror_test_button
import zed.rainxch.githubstore.core.presentation.res.mirror_test_dns_fail
import zed.rainxch.githubstore.core.presentation.res.mirror_test_failed
import zed.rainxch.githubstore.core.presentation.res.mirror_test_http_error
import zed.rainxch.githubstore.core.presentation.res.mirror_test_success
import zed.rainxch.githubstore.core.presentation.res.mirror_test_timeout
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup
import zed.rainxch.tweaks.presentation.components.shell.SettingsRow
import zed.rainxch.tweaks.presentation.components.shell.SettingsSectionHead
import zed.rainxch.tweaks.presentation.components.shell.TweaksDecorSlot
import zed.rainxch.tweaks.presentation.components.shell.tweaksKicker
import zed.rainxch.tweaks.presentation.mirror.components.CustomMirrorDialog
import zed.rainxch.tweaks.presentation.mirror.components.DeployYourOwnHint

@Composable
fun MirrorPickerRoot(
    onNavigateBack: () -> Unit,
    onOpenConnectivitySettings: (() -> Unit)? = null,
    viewModel: MirrorPickerViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val toastState = rememberKomiToastState()
    val coroutineScope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    ObserveAsEvents(viewModel.events) { event ->
        when (event) {
            is MirrorPickerEvent.MirrorRemovedNotice -> {
                coroutineScope.launch {
                    toastState.warning(
                        getString(
                            Res.string.mirror_removed_toast,
                            event.notice.displayName,
                        ),
                    )
                    viewModel.onAction(MirrorPickerAction.OnRemovedNoticeShown(event.notice))
                }
            }

            is MirrorPickerEvent.FastestMirrorChosen -> {
                coroutineScope.launch {
                    val name =
                        if (event.mirror.id == MirrorConfig.CUSTOM_ID) {
                            getString(Res.string.mirror_custom_dialog_title)
                        } else {
                            event.mirror.name
                        }
                    toastState.success(getString(Res.string.mirror_fastest_chosen, name, event.latencyMs))
                }
            }

            MirrorPickerEvent.NoMirrorResponded -> {
                coroutineScope.launch {
                    toastState.warning(getString(Res.string.mirror_no_mirror_responded))
                }
            }

            MirrorPickerEvent.MinimumReleaseRouteRequired -> {
                coroutineScope.launch {
                    toastState.warning(getString(Res.string.mirror_pool_min_release_hint))
                }
            }

            is MirrorPickerEvent.OpenUrl -> {
                uriHandler.openUri(event.url)
            }
        }
    }

    KomiScaffold(
        toastState = toastState,
        grid = true,
        screentone = true,
        topBar = {
            KomiTopBar(
                title = stringResource(Res.string.mirror_picker_title),
                titleAccent = tweaksKicker(TweaksDecorSlot.Mirror),
                onBack = onNavigateBack,
            )
        },
    ) { padding ->
        val colors = LocalPersonality.current.colors
        val mode = state.routingMode
        val official = state.mirrors.filter { it.type == MirrorType.OFFICIAL }
        val community = state.mirrors.filter { it.type == MirrorType.COMMUNITY }
        val poolEnabledIds = (state.preference as? MirrorPreference.AutoPool)?.enabledIds.orEmpty()
        val enabledReleaseCount =
            state.mirrors.count { it.id in poolEnabledIds && TrafficKind.RELEASE_ASSET in it.trafficKinds }

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            KomiSegmented(
                selected = mode,
                items =
                    persistentListOf(
                        KomiSegmentedItem(
                            value = MirrorRoutingMode.DIRECT_ONLY,
                            title = stringResource(Res.string.mirror_mode_direct_only),
                        ),
                        KomiSegmentedItem(
                            value = MirrorRoutingMode.AUTO_POOL,
                            title = stringResource(Res.string.mirror_mode_auto_pool),
                        ),
                        KomiSegmentedItem(
                            value = MirrorRoutingMode.PINNED_SINGLE,
                            title = stringResource(Res.string.mirror_mode_pinned_single),
                        ),
                    ),
                onSelect = { viewModel.onAction(MirrorPickerAction.OnSelectMode(it)) },
                modifier = Modifier.fillMaxWidth(),
            )

            KomiText(
                text =
                    if (state.isChoosingPinnedMirror) {
                        stringResource(Res.string.mirror_pinned_choose_hint)
                    } else {
                        modeDescription(mode)
                    },
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
            )

            val pinnedPref = state.preference as? MirrorPreference.PinnedSingle
            if (pinnedPref != null && pinnedPref.id != MirrorConfig.DIRECT_ID) {
                SettingsGroup {
                    SettingsRow(
                        title = stringResource(Res.string.mirror_pinned_only_this_mirror),
                        subtitle = stringResource(Res.string.mirror_pinned_only_this_mirror_desc),
                        last = true,
                        onClick = {
                            viewModel.onAction(
                                MirrorPickerAction.OnSetPinnedOnlyThisMirror(!pinnedPref.onlyThisMirror),
                            )
                        },
                        trailing = {
                            KomiSwitch(
                                checked = pinnedPref.onlyThisMirror,
                                onCheckedChange = {
                                    viewModel.onAction(MirrorPickerAction.OnSetPinnedOnlyThisMirror(it))
                                },
                            )
                        },
                    )
                }
            }

            if (onOpenConnectivitySettings != null) {
                KomiButton(
                    onClick = onOpenConnectivitySettings,
                    label = stringResource(Res.string.mirror_open_connectivity_settings),
                    variant = KomiButtonVariant.Outline,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            SettingsSectionHead(
                stringResource(Res.string.mirror_section_official),
                TweaksDecorSlot.MirrorOfficial,
            )
            SettingsGroup {
                SettingsRow(
                    title = stringResource(Res.string.mirror_measure_active),
                    subtitle =
                        stringResource(
                            if (state.isMeasuringLatencies) {
                                Res.string.mirror_measuring
                            } else {
                                Res.string.mirror_measure_active_sub
                            },
                        ),
                    last = false,
                    onClick = { viewModel.onAction(MirrorPickerAction.OnMeasureLatencies) },
                    trailing = {
                        KomiIconButton(
                            icon = Icons.Filled.Speed,
                            contentDescription = stringResource(Res.string.mirror_measure_latency),
                            enabled = !state.isMeasuringLatencies,
                            onClick = { viewModel.onAction(MirrorPickerAction.OnMeasureLatencies) },
                        )
                    },
                )
                SettingsRow(
                    title = stringResource(Res.string.mirror_pick_fastest),
                    subtitle = stringResource(Res.string.mirror_pick_fastest_sub),
                    last = official.isEmpty(),
                    onClick = { viewModel.onAction(MirrorPickerAction.OnPickFastest) },
                    trailing = {
                        KomiButton(
                            onClick = { viewModel.onAction(MirrorPickerAction.OnPickFastest) },
                            label = stringResource(Res.string.mirror_pick_fastest),
                            variant = KomiButtonVariant.Tonal,
                            enabled = !state.isMeasuringLatencies,
                            loading = state.isPickingFastest,
                        )
                    },
                )
                official.forEachIndexed { index, mirror ->
                    RouteCandidateRow(
                        mirror = mirror,
                        mode = mode,
                        preference = state.preference,
                        measuredMs = state.measuredLatencies[mirror.id],
                        enabledReleaseCount = enabledReleaseCount,
                        last = index == official.lastIndex,
                        onTogglePool = { viewModel.onAction(MirrorPickerAction.OnTogglePoolMirror(mirror.id)) },
                        onPin = { viewModel.onAction(MirrorPickerAction.OnPinMirror(mirror.id)) },
                    )
                }
            }

            if (mode != MirrorRoutingMode.DIRECT_ONLY) {
                SettingsSectionHead(
                    stringResource(Res.string.mirror_section_community),
                    TweaksDecorSlot.MirrorCommunity,
                )
                SettingsGroup {
                    community.forEachIndexed { index, mirror ->
                        RouteCandidateRow(
                            mirror = mirror,
                            mode = mode,
                            preference = state.preference,
                            measuredMs = state.measuredLatencies[mirror.id],
                            enabledReleaseCount = enabledReleaseCount,
                            last = false,
                            onTogglePool = { viewModel.onAction(MirrorPickerAction.OnTogglePoolMirror(mirror.id)) },
                            onPin = { viewModel.onAction(MirrorPickerAction.OnPinMirror(mirror.id)) },
                        )
                    }
                    SettingsRow(
                        title = stringResource(Res.string.mirror_custom_label),
                        subtitle =
                            if (state.customTemplate.isNotBlank()) {
                                stringResource(Res.string.mirror_custom_configured, state.customTemplate)
                            } else {
                                stringResource(Res.string.mirror_custom_not_configured)
                            },
                        last = true,
                        onClick = { viewModel.onAction(MirrorPickerAction.OnCustomMirrorClicked) },
                    )
                }
            }

            KomiButton(
                onClick = { viewModel.onAction(MirrorPickerAction.OnTestConnection) },
                label = stringResource(Res.string.mirror_test_button),
                variant = KomiButtonVariant.Primary,
                enabled = !state.isTesting,
                loading = state.isTesting,
                modifier = Modifier.fillMaxWidth(),
            )
            state.testResult?.let { result ->
                KomiText(
                    text = formatTestResult(result),
                    role = KomiTextRole.Body,
                    color = colors.onSurface,
                )
            }

            Spacer(Modifier.height(4.dp))
            DeployYourOwnHint(onClick = { viewModel.onAction(MirrorPickerAction.OnDeployYourOwnClicked) })
        }
    }

    if (state.isCustomDialogVisible) {
        CustomMirrorDialog(
            draft = state.customDraft,
            error = state.customDraftError,
            onDraftChange = { viewModel.onAction(MirrorPickerAction.OnCustomDraftChanged(it)) },
            onConfirm = { viewModel.onAction(MirrorPickerAction.OnCustomMirrorConfirm) },
            onDismiss = { viewModel.onAction(MirrorPickerAction.OnCustomMirrorDismiss) },
            showClear = state.customTemplate.isNotBlank(),
            onClear = { viewModel.onAction(MirrorPickerAction.OnCustomMirrorClear) },
        )
    }
}

@Composable
private fun modeDescription(mode: MirrorRoutingMode): String =
    when (mode) {
        MirrorRoutingMode.DIRECT_ONLY -> stringResource(Res.string.mirror_mode_direct_only_desc)
        MirrorRoutingMode.AUTO_POOL -> stringResource(Res.string.mirror_mode_auto_pool_desc)
        MirrorRoutingMode.PINNED_SINGLE -> stringResource(Res.string.mirror_mode_pinned_single_desc)
    }

@Suppress("LongParameterList")
@Composable
private fun RouteCandidateRow(
    mirror: MirrorConfig,
    mode: MirrorRoutingMode,
    preference: MirrorPreference,
    measuredMs: Int?,
    enabledReleaseCount: Int,
    last: Boolean,
    onTogglePool: () -> Unit,
    onPin: () -> Unit,
) {
    val supportsRelease = TrafficKind.RELEASE_ASSET in mirror.trafficKinds
    val subtitle = routeSubtitle(mirror, mode, measuredMs, supportsRelease)
    val displayTitle =
        if (mirror.id == MirrorConfig.CUSTOM_ID) {
            stringResource(Res.string.mirror_custom_dialog_title)
        } else {
            mirror.name
        }

    when (mode) {
        MirrorRoutingMode.DIRECT_ONLY -> {
            SettingsRow(
                title = displayTitle,
                subtitle = subtitle,
                last = last,
                trailing = { KomiRadioButton(selected = mirror.id == MirrorConfig.DIRECT_ID, onClick = null) },
            )
        }

        MirrorRoutingMode.AUTO_POOL -> {
            val checked = preference is MirrorPreference.AutoPool && mirror.id in preference.enabledIds
            val canToggle = !(checked && supportsRelease && enabledReleaseCount <= 1)
            SettingsRow(
                title = displayTitle,
                subtitle = subtitle,
                enabled = canToggle,
                last = last,
                onClick = if (canToggle) onTogglePool else null,
                trailing = {
                    KomiCheckbox(
                        checked = checked,
                        onCheckedChange = null,
                        enabled = canToggle,
                    )
                },
            )
        }

        MirrorRoutingMode.PINNED_SINGLE -> {
            val selected = preference is MirrorPreference.PinnedSingle && preference.id == mirror.id
            SettingsRow(
                title = displayTitle,
                subtitle = subtitle,
                enabled = supportsRelease,
                last = last,
                onClick = if (supportsRelease) onPin else null,
                trailing = {
                    KomiRadioButton(
                        selected = selected,
                        onClick = null,
                        enabled = supportsRelease,
                    )
                },
            )
        }
    }
}

@Composable
private fun routeSubtitle(
    mirror: MirrorConfig,
    mode: MirrorRoutingMode,
    measuredMs: Int?,
    supportsRelease: Boolean,
): String? {
    val statusLabel = mirrorStatusLabel(mirror, measuredMs)
    return when {
        !supportsRelease && mode == MirrorRoutingMode.PINNED_SINGLE -> {
            stringResource(Res.string.mirror_raw_only_pinned_hint)
        }

        !supportsRelease -> {
            val badge = stringResource(Res.string.mirror_raw_only_badge)
            if (statusLabel.isNullOrBlank()) badge else "$statusLabel | $badge"
        }

        else -> {
            statusLabel
        }
    }
}

@Composable
private fun mirrorStatusLabel(
    mirror: MirrorConfig,
    measuredMs: Int?,
): String? {
    if (measuredMs != null) {
        return stringResource(Res.string.mirror_latency_local, measuredMs)
    }
    return when (mirror.status) {
        MirrorStatus.OK -> mirror.latencyMs?.let { stringResource(Res.string.mirror_status_ok, it) }
        MirrorStatus.DEGRADED -> mirror.latencyMs?.let { stringResource(Res.string.mirror_status_degraded, it) }
        MirrorStatus.DOWN -> stringResource(Res.string.mirror_status_down)
        MirrorStatus.UNKNOWN -> stringResource(Res.string.mirror_status_unknown)
    }
}

@Composable
private fun formatTestResult(result: TestResult): String =
    when (result) {
        is TestResult.Success -> stringResource(Res.string.mirror_test_success, result.latencyMs)
        is TestResult.HttpError -> stringResource(Res.string.mirror_test_http_error, result.code)
        TestResult.Timeout -> stringResource(Res.string.mirror_test_timeout)
        TestResult.DnsFailure -> stringResource(Res.string.mirror_test_dns_fail)
        TestResult.Other -> stringResource(Res.string.mirror_test_failed)
    }
