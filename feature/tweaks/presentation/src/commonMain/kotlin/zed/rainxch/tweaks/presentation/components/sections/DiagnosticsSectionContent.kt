package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import zed.rainxch.core.domain.diagnostics.DiagnosticExportScope
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.chips.KomiChip
import zed.rainxch.core.presentation.components.inputs.KomiTextField
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.formatFileSize
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_cancel
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_capacity_error
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_capacity_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_clear_action
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_clear_confirm
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_clear_confirm_action
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_display_hint
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_display_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_empty_filtered
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_empty_hidden
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_export_all
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_export_current
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_load_more
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_records_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_share_action
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_share_error
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_storage_title
import zed.rainxch.githubstore.core.presentation.res.tweaks_diagnostics_warning
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup
import zed.rainxch.tweaks.presentation.components.shell.SettingsRow
import zed.rainxch.tweaks.presentation.diagnostics.DiagnosticsState
import zed.rainxch.tweaks.presentation.diagnostics.DiagnosticsViewModel

@Composable
fun DiagnosticsSectionContent(
    modifier: Modifier = Modifier,
    viewModel: DiagnosticsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DisplayLevels(state, viewModel::onToggleLevel)
        Capacity(state, viewModel::onCapacityChanged, viewModel::onCapacityCommit)
        Export(
            state = state,
            onRequestExport = viewModel::onRequestExport,
            onConfirmExport = viewModel::onConfirmExport,
            onDismissExport = viewModel::onDismissExport,
        )
        Clear(
            state = state,
            onRequestClear = viewModel::onRequestClear,
            onConfirmClear = viewModel::onConfirmClear,
            onDismissClear = viewModel::onDismissClear,
        )
        Records(state, viewModel::onLoadMore)
    }
}

@Composable
private fun DisplayLevels(
    state: DiagnosticsState,
    onToggleLevel: (DiagnosticSeverity) -> Unit,
) {
    SettingsGroup {
        SettingsRow(
            title = stringResource(Res.string.tweaks_diagnostics_display_title),
            subtitle = stringResource(Res.string.tweaks_diagnostics_display_hint),
            last = true,
        )
    }
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DiagnosticSeverity.entries.forEach { level ->
            KomiChip(
                label = level.name,
                selected = level in state.visibleLevels,
                onClick = { onToggleLevel(level) },
            )
        }
    }
}

@Suppress("ktlint:compose:multiple-emitters-check")
@Composable
private fun Capacity(
    state: DiagnosticsState,
    onCapacityChange: (String) -> Unit,
    onCapacityCommit: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var wasFocused by remember { mutableStateOf(false) }
        KomiTextField(
            value = state.capacityDraft,
            onValueChange = onCapacityChange,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focusState ->
                        if (wasFocused && !focusState.isFocused) {
                            keyboardController?.hide()
                            onCapacityCommit()
                        }
                        wasFocused = focusState.isFocused
                    },
            label = stringResource(Res.string.tweaks_diagnostics_capacity_title),
            error = if (state.capacityError) stringResource(Res.string.tweaks_diagnostics_capacity_error) else null,
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
            onCommit = {
                focusManager.clearFocus()
                keyboardController?.hide()
            },
            trailing = {
                KomiText(
                    text = "MiB",
                    role = KomiTextRole.Caption,
                    color = LocalPersonality.current.colors.onSurfaceVariant,
                )
            },
        )
        state.status?.let { status ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                KomiText(
                    text = stringResource(Res.string.tweaks_diagnostics_storage_title),
                    role = KomiTextRole.Caption,
                )
                KomiText(
                    text = "${formatFileSize(status.usedBytes)} / ${formatFileSize(status.capacity.bytes)}",
                    role = KomiTextRole.Caption,
                    color = LocalPersonality.current.colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Export(
    state: DiagnosticsState,
    onRequestExport: (DiagnosticExportScope) -> Unit,
    onConfirmExport: () -> Unit,
    onDismissExport: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.shareError) {
            KomiText(
                text = stringResource(Res.string.tweaks_diagnostics_share_error),
                role = KomiTextRole.Caption,
                color = LocalPersonality.current.colors.error,
            )
        }
        if (state.pendingExport != null) {
            KomiText(
                text = stringResource(Res.string.tweaks_diagnostics_warning),
                role = KomiTextRole.Body,
                color = LocalPersonality.current.colors.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KomiButton(
                    onClick = onConfirmExport,
                    label = stringResource(Res.string.tweaks_diagnostics_share_action),
                    variant = KomiButtonVariant.Primary,
                    size = KomiButtonSize.Sm,
                )
                KomiButton(
                    onClick = onDismissExport,
                    label = stringResource(Res.string.tweaks_diagnostics_cancel),
                    variant = KomiButtonVariant.Tonal,
                    size = KomiButtonSize.Sm,
                )
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KomiButton(
                    onClick = { onRequestExport(DiagnosticExportScope.CURRENT_RESULTS) },
                    label = stringResource(Res.string.tweaks_diagnostics_export_current),
                    variant = KomiButtonVariant.Tonal,
                    size = KomiButtonSize.Sm,
                )
                KomiButton(
                    onClick = { onRequestExport(DiagnosticExportScope.ALL_RETAINED) },
                    label = stringResource(Res.string.tweaks_diagnostics_export_all),
                    variant = KomiButtonVariant.Tonal,
                    size = KomiButtonSize.Sm,
                )
            }
        }
    }
}

@Composable
private fun Clear(
    state: DiagnosticsState,
    onRequestClear: () -> Unit,
    onConfirmClear: () -> Unit,
    onDismissClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.showClearConfirm) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                KomiText(
                    text = stringResource(Res.string.tweaks_diagnostics_clear_confirm),
                    role = KomiTextRole.Body,
                    color = LocalPersonality.current.colors.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KomiButton(
                        onClick = onConfirmClear,
                        label = stringResource(Res.string.tweaks_diagnostics_clear_confirm_action),
                        variant = KomiButtonVariant.Primary,
                        size = KomiButtonSize.Sm,
                    )
                    KomiButton(
                        onClick = onDismissClear,
                        label = stringResource(Res.string.tweaks_diagnostics_cancel),
                        variant = KomiButtonVariant.Tonal,
                        size = KomiButtonSize.Sm,
                    )
                }
            }
        } else {
            KomiButton(
                onClick = onRequestClear,
                label = stringResource(Res.string.tweaks_diagnostics_clear_action),
                variant = KomiButtonVariant.Tonal,
                size = KomiButtonSize.Sm,
            )
        }
    }
}

@Composable
private fun Records(
    state: DiagnosticsState,
    onLoadMore: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        KomiText(
            text = stringResource(Res.string.tweaks_diagnostics_records_title),
            role = KomiTextRole.SectionTitle,
        )
        when {
            state.visibleLevels.isEmpty() -> {
                KomiText(
                    text = stringResource(Res.string.tweaks_diagnostics_empty_hidden),
                    role = KomiTextRole.Caption,
                    color = LocalPersonality.current.colors.onSurfaceVariant,
                )
            }

            state.records.isEmpty() && !state.isLoading -> {
                KomiText(
                    text = stringResource(Res.string.tweaks_diagnostics_empty_filtered),
                    role = KomiTextRole.Caption,
                    color = LocalPersonality.current.colors.onSurfaceVariant,
                )
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(state.records, key = { "${it.level}:${it.recordOrder}" }) { record ->
                        Column {
                            KomiText(
                                text = record.level.name,
                                role = KomiTextRole.Caption,
                                color = LocalPersonality.current.colors.primary,
                            )
                            KomiText(
                                text = record.line,
                                role = KomiTextRole.Caption,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (state.hasMore) {
                        item {
                            KomiButton(
                                onClick = onLoadMore,
                                label = stringResource(Res.string.tweaks_diagnostics_load_more),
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
