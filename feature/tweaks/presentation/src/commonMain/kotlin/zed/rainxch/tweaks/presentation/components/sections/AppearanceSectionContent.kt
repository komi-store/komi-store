package zed.rainxch.tweaks.presentation.components.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.isDesktop
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.domain.model.appearance.ContentWidth
import zed.rainxch.core.domain.model.appearance.MangaPaperId
import zed.rainxch.core.domain.model.appearance.RainMotion
import zed.rainxch.core.domain.repository.SYSTEM_DEFAULT_DISPLAY_MODE_ID
import zed.rainxch.core.presentation.components.inputs.KomiSwitch
import zed.rainxch.core.presentation.components.overlays.KomiDropdown
import zed.rainxch.core.presentation.components.overlays.KomiMenuItem
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.displayName
import zed.rainxch.core.presentation.utils.rememberDisplayModeOptions
import zed.rainxch.githubstore.core.presentation.res.*
import zed.rainxch.tweaks.presentation.TweaksAction
import zed.rainxch.tweaks.presentation.TweaksState
import zed.rainxch.tweaks.presentation.components.shell.SettingsGroup
import zed.rainxch.tweaks.presentation.components.shell.SettingsRow
import zed.rainxch.tweaks.presentation.components.shell.SettingsValuePill
import kotlin.math.roundToInt
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import zed.rainxch.core.presentation.components.buttons.KomiIconButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiSegmented
import zed.rainxch.core.presentation.components.buttons.KomiSegmentedItem
import zed.rainxch.githubstore.core.presentation.res.repo_layout_grid
import zed.rainxch.githubstore.core.presentation.res.repo_layout_list
import zed.rainxch.githubstore.core.presentation.res.repo_layout_title
import zed.rainxch.tweaks.presentation.components.shell.settingsRowDivider

private enum class ModeChoice { LIGHT, DARK, SYSTEM }

private fun isDarkToChoice(value: Boolean?): ModeChoice =
    when (value) {
        true -> ModeChoice.DARK
        false -> ModeChoice.LIGHT
        null -> ModeChoice.SYSTEM
    }

private fun choiceToIsDark(choice: ModeChoice): Boolean? =
    when (choice) {
        ModeChoice.DARK -> true
        ModeChoice.LIGHT -> false
        ModeChoice.SYSTEM -> null
    }

private fun showsAmoledToggle(
    personality: AppPersonality,
    isDarkTheme: Boolean?,
): Boolean =
    when (personality) {
        // AMOLED forces near-black surfaces — only meaningful where a dark surface is
        // actually rendered. Classic Light never applies it (hide); Dark + System keep it.
        AppPersonality.CLASSIC -> isDarkTheme != false
        // Manga's Night paper is inherently pure-black, so there is nothing to toggle.
        AppPersonality.MANGA -> false
    }

@Composable
fun appearanceSectionContent(
    state: TweaksState,
    onAction: (TweaksAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val desktop = isDesktop()
    val displayModes = rememberDisplayModeOptions()
    val amoledVisible = showsAmoledToggle(state.selectedPersonality, state.isDarkTheme)
    SettingsGroup(modifier = modifier) {
        when (state.selectedPersonality) {
            AppPersonality.MANGA -> {
                PaperRow(selected = state.mangaPaper, onSelect = { onAction(TweaksAction.OnMangaPaperSelected(it)) })

                if (state.mangaPaper == MangaPaperId.NORD) {
                    SettingsRow(
                        title = stringResource(Res.string.rain_test_title),
                        subtitle = stringResource(Res.string.rain_test_description),
                        trailing = {
                            KomiSegmented(
                                selected = state.rainMotion,
                                onSelect = { onAction(TweaksAction.OnRainMotionSelected(it)) },
                                size = KomiIconButtonSize.Sm,
                                items =
                                    persistentListOf(
                                        KomiSegmentedItem(value = RainMotion.STILL, title = stringResource(Res.string.rain_test_still)),
                                        KomiSegmentedItem(value = RainMotion.GENTLE, title = stringResource(Res.string.rain_test_gentle)),
                                        KomiSegmentedItem(value = RainMotion.LIVELY, title = stringResource(Res.string.rain_test_lively)),
                                    ),
                            )
                        },
                    )
                }
            }

            AppPersonality.CLASSIC -> {
                SettingsRow(
                    title = stringResource(Res.string.appearance_section_mode),
                    trailing = {
                        KomiSegmented(
                            selected = isDarkToChoice(state.isDarkTheme),
                            onSelect = { onAction(TweaksAction.OnDarkThemeChange(choiceToIsDark(it))) },
                            size = KomiIconButtonSize.Sm,
                            items =
                                persistentListOf(
                                    KomiSegmentedItem(value = ModeChoice.LIGHT, title = stringResource(Res.string.theme_light)),
                                    KomiSegmentedItem(value = ModeChoice.DARK, title = stringResource(Res.string.theme_dark)),
                                    KomiSegmentedItem(value = ModeChoice.SYSTEM, title = stringResource(Res.string.theme_system)),
                                ),
                        )
                    },
                )

                if (amoledVisible) {
                    SettingsRow(
                        title = stringResource(Res.string.amoled_black_theme),
                        subtitle = stringResource(Res.string.amoled_black_description),
                        trailing = {
                            KomiSwitch(
                                checked = state.isAmoledThemeEnabled,
                                onCheckedChange = { onAction(TweaksAction.OnAmoledThemeToggled(it)) },
                            )
                        },
                    )
                }
            }
        }

        // How Explore, Top Charts and Search lay out repositories.
        SettingsRow(
            title = stringResource(Res.string.repo_layout_title),
            last = !desktop && displayModes.isEmpty(),
            trailing = {
                KomiSegmented(
                    selected = state.isRepoGridLayout,
                    onSelect = { onAction(TweaksAction.OnRepoLayoutSelected(it)) },
                    size = KomiIconButtonSize.Sm,
                    items =
                        persistentListOf(
                            KomiSegmentedItem(value = false, title = stringResource(Res.string.repo_layout_list)),
                            KomiSegmentedItem(value = true, title = stringResource(Res.string.repo_layout_grid)),
                        ),
                )
            },
        )

        if (displayModes.isNotEmpty()) {
            val displayModeEntries =
                (
                    listOf(
                        KomiMenuItem(
                            id = SYSTEM_DEFAULT_DISPLAY_MODE_ID.toString(),
                            label = stringResource(Res.string.display_mode_auto),
                        ),
                    ) +
                        displayModes.map { mode ->
                            KomiMenuItem(
                                id = mode.id.toString(),
                                label =
                                    stringResource(
                                        Res.string.display_mode_option,
                                        mode.widthPx,
                                        mode.heightPx,
                                        mode.refreshRate.roundToInt(),
                                    ),
                            )
                        }
                ).toImmutableList()
            // MainActivity applies a stored mode the display no longer reports as the system default.
            val selectedDisplayMode =
                displayModeEntries.firstOrNull { it.id == state.displayModeId.toString() } ?: displayModeEntries.first()
            KomiDropdown(
                entries = displayModeEntries,
                onSelect = { item -> onAction(TweaksAction.OnDisplayModeSelected(item.id.toInt())) },
                value = selectedDisplayMode.id,
                trigger = { onClick ->
                    SettingsRow(
                        title = stringResource(Res.string.display_mode_title),
                        subtitle = stringResource(Res.string.display_mode_description),
                        last = !desktop,
                        onClick = onClick,
                        trailing = { SettingsValuePill(value = selectedDisplayMode.label, onClick = onClick) },
                    )
                },
            )
        }

        if (desktop) {
            SettingsRow(
                title = stringResource(Res.string.scrollbar_option_title),
                subtitle = stringResource(Res.string.scrollbar_option_description),
                trailing = {
                    KomiSwitch(
                        checked = state.isScrollbarEnabled,
                        onCheckedChange = { onAction(TweaksAction.OnScrollbarToggled(it)) },
                    )
                },
            )

            SettingsRow(
                title = stringResource(Res.string.content_width_title),
                subtitle = stringResource(Res.string.content_width_description),
                last = true,
                trailing = {
                    KomiSegmented(
                        selected = state.contentWidth,
                        onSelect = { onAction(TweaksAction.OnContentWidthSelected(it)) },
                        size = KomiIconButtonSize.Sm,
                        items = ContentWidth.entries.map { KomiSegmentedItem(value = it, title = it.displayName) }.toImmutableList(),
                    )
                },
            )
        }
    }
}

// Four names do not fit beside the title on a small phone in every language, so the picker wraps
// below it there.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaperRow(
    selected: MangaPaperId,
    onSelect: (MangaPaperId) -> Unit,
) {
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .settingsRowDivider(LocalPersonality.current.colors.divider, show = true, thickness = 1.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        KomiText(
            text = stringResource(Res.string.appearance_section_paper),
            role = KomiTextRole.ItemTitle,
            color = LocalPersonality.current.colors.onSurface,
            modifier = Modifier.padding(end = 14.dp),
        )
        KomiSegmented(
            selected = selected,
            onSelect = onSelect,
            size = KomiIconButtonSize.Sm,
            items =
                persistentListOf(
                    KomiSegmentedItem(value = MangaPaperId.DAY, title = stringResource(Res.string.paper_day)),
                    KomiSegmentedItem(value = MangaPaperId.DUSK, title = stringResource(Res.string.paper_dusk)),
                    KomiSegmentedItem(value = MangaPaperId.NORD, title = stringResource(Res.string.paper_rain)),
                    KomiSegmentedItem(value = MangaPaperId.NIGHT, title = stringResource(Res.string.paper_night)),
                ),
        )
    }
}
