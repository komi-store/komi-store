package zed.rainxch.githubstore.app.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.layout.currentWindowSize
import zed.rainxch.core.presentation.layout.formFactorFor
import zed.rainxch.core.presentation.layout.isCompact
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.MangaPersonality
import zed.rainxch.core.presentation.personality.manga.decoration.gridPaper
import zed.rainxch.core.presentation.personality.manga.decoration.hardShadow
import zed.rainxch.core.presentation.personality.manga.decoration.screentoneCorner
import zed.rainxch.core.presentation.personality.utils.PersonalityPreview
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.onboarding_get_started
import zed.rainxch.githubstore.core.presentation.res.onboarding_skip
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_hint
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_subtitle
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_title
import zed.rainxch.tweaks.presentation.components.appearance.AppearanceHeadline
import zed.rainxch.tweaks.presentation.components.shell.SettingsSectionHead
import zed.rainxch.tweaks.presentation.components.shell.TweaksDecorSlot

@Composable
fun ThemeOnboardingSheet(
    selectedPersonality: AppPersonality,
    selectedAccent: AccentId,
    onSelectPersonality: (AppPersonality) -> Unit,
    onSelectAccent: (AccentId) -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
) {
    val windowSize = currentWindowSize()
    val isCompact = formFactorFor(windowSize.width).isCompact

    if (isCompact) {
        ThemeOnboardingBottomSheet(
            selectedPersonality = selectedPersonality,
            selectedAccent = selectedAccent,
            onSelectPersonality = onSelectPersonality,
            onSelectAccent = onSelectAccent,
            onConfirm = onConfirm,
            onSkip = onSkip,
            maxHeight = windowSize.height * 0.88f,
        )
    } else {
        ThemeOnboardingCenterDialog(
            selectedPersonality = selectedPersonality,
            selectedAccent = selectedAccent,
            onSelectPersonality = onSelectPersonality,
            onSelectAccent = onSelectAccent,
            onConfirm = onConfirm,
            onSkip = onSkip,
            maxHeight = windowSize.height * 0.9f,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeOnboardingBottomSheet(
    selectedPersonality: AppPersonality,
    selectedAccent: AccentId,
    onSelectPersonality: (AppPersonality) -> Unit,
    onSelectAccent: (AccentId) -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
    maxHeight: Dp,
) {
    val personality = LocalPersonality.current
    val colors = personality.colors
    val isManga = personality is MangaPersonality
    val containerColor by animateColorAsState(
        targetValue = colors.background,
        animationSpec = personality.motion.defaultEffects(),
        label = "onboardingSheetBg",
    )
    val topCorner by animateDpAsState(
        targetValue = if (isManga) 0.dp else personality.shape.corner,
        animationSpec = personality.motion.defaultSpatial(),
        label = "onboardingSheetCorner",
    )
    val topRuleHeight by animateDpAsState(
        targetValue = if (isManga) 4.dp else 0.dp,
        animationSpec = personality.motion.defaultSpatial(),
        label = "onboardingTopRule",
    )
    val sheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )

    ModalBottomSheet(
        onDismissRequest = onSkip,
        sheetState = sheetState,
        // The spring swings below zero on its way to Manga's square corners, and a negative corner crashes.
        shape = topCorner.coerceAtLeast(0.dp).let { RoundedCornerShape(topStart = it, topEnd = it) },
        containerColor = containerColor,
        contentColor = colors.onSurface,
        scrimColor = colors.scrimOverlay,
        dragHandle = null,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (topRuleHeight > 0.dp) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(topRuleHeight)
                            .background(colors.outline),
                )
            }
            ThemeOnboardingSurface(
                selectedPersonality = selectedPersonality,
                selectedAccent = selectedAccent,
                onSelectPersonality = onSelectPersonality,
                onSelectAccent = onSelectAccent,
                onConfirm = onConfirm,
                onSkip = onSkip,
                showGrabber = true,
                maxHeight = maxHeight,
            )
        }
    }
}

@Composable
private fun ThemeOnboardingCenterDialog(
    selectedPersonality: AppPersonality,
    selectedAccent: AccentId,
    onSelectPersonality: (AppPersonality) -> Unit,
    onSelectAccent: (AccentId) -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
    maxHeight: Dp,
) {
    val personality = LocalPersonality.current
    val colors = personality.colors
    val isManga = personality is MangaPersonality
    val containerColor by animateColorAsState(
        targetValue = colors.background,
        animationSpec = personality.motion.defaultEffects(),
        label = "onboardingDialogBg",
    )
    val corner by animateDpAsState(
        targetValue = if (isManga) 0.dp else personality.shape.corner,
        animationSpec = personality.motion.defaultSpatial(),
        label = "onboardingDialogCorner",
    )
    val borderWidth by animateDpAsState(
        targetValue = if (isManga) personality.shape.borderPanel + 1.dp else 0.dp,
        animationSpec = personality.motion.defaultSpatial(),
        label = "onboardingDialogBorder",
    )
    val borderColor by animateColorAsState(
        targetValue = if (isManga) colors.outline else Color.Transparent,
        animationSpec = personality.motion.defaultEffects(),
        label = "onboardingDialogBorderColor",
    )
    val dialogShape = if (corner > 0.dp) RoundedCornerShape(corner) else RectangleShape

    Dialog(
        onDismissRequest = onSkip,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .then(
                            if (isManga) {
                                Modifier.hardShadow(DpOffset(14.dp, 14.dp), colors.shadow)
                            } else {
                                Modifier
                            },
                        ).clip(dialogShape)
                        .background(containerColor, dialogShape)
                        .then(
                            if (borderWidth > 0.dp) {
                                Modifier.border(borderWidth, borderColor, dialogShape)
                            } else {
                                Modifier
                            },
                        ),
            ) {
                ThemeOnboardingSurface(
                    selectedPersonality = selectedPersonality,
                    selectedAccent = selectedAccent,
                    onSelectPersonality = onSelectPersonality,
                    onSelectAccent = onSelectAccent,
                    onConfirm = onConfirm,
                    onSkip = onSkip,
                    showGrabber = false,
                    maxHeight = maxHeight,
                )
            }
        }
    }
}

@Composable
internal fun ThemeOnboardingSurface(
    selectedPersonality: AppPersonality,
    selectedAccent: AccentId,
    onSelectPersonality: (AppPersonality) -> Unit,
    onSelectAccent: (AccentId) -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
    showGrabber: Boolean,
    maxHeight: Dp,
) {
    val personality = LocalPersonality.current
    val colors = personality.colors
    val isManga = personality is MangaPersonality
    val bgModifier =
        if (isManga) {
            Modifier
                .gridPaper(color = colors.onSurface, opacity = colors.gridOpacity)
                .screentoneCorner(
                    color = colors.onSurface,
                    opacity = colors.screentoneOpacity,
                    boost = 1.6f,
                    regionWidth = 150.dp,
                    regionHeight = 110.dp,
                )
        } else {
            Modifier
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .then(bgModifier)
                .padding(horizontal = 16.dp)
                .padding(top = 14.dp, bottom = 22.dp),
    ) {
        if (showGrabber) {
            SheetGrabber(isManga = isManga)
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
        ) {
            SettingsSectionHead(
                label = stringResource(Res.string.onboarding_theme_title),
                slot = TweaksDecorSlot.LookAndFeel,
                modifier = Modifier.padding(bottom = 8.dp).semantics(mergeDescendants = true) { heading() },
            )

            KomiText(
                text = stringResource(Res.string.onboarding_theme_subtitle),
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
            )

            Spacer(Modifier.height(14.dp))

            AppearanceHeadline(
                personality = selectedPersonality,
                accent = selectedAccent,
                onPersonalitySelected = onSelectPersonality,
                onAccentSelected = onSelectAccent,
            )

            Spacer(Modifier.height(12.dp))

            KomiText(
                text = stringResource(Res.string.onboarding_theme_hint),
                role = KomiTextRole.Caption,
                color = colors.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KomiButton(
                onClick = onSkip,
                label = stringResource(Res.string.onboarding_skip),
                variant = KomiButtonVariant.Text,
            )
            KomiButton(
                onClick = onConfirm,
                label = stringResource(Res.string.onboarding_get_started),
                variant = KomiButtonVariant.Primary,
            )
        }
    }
}

@Composable
private fun SheetGrabber(isManga: Boolean) {
    val colors = LocalPersonality.current.colors
    val grabberWidth by animateDpAsState(
        targetValue = if (isManga) 46.dp else 32.dp,
        animationSpec = LocalPersonality.current.motion.defaultSpatial(),
        label = "grabberWidth",
    )
    val grabberHeight by animateDpAsState(
        targetValue = if (isManga) 5.dp else 4.dp,
        animationSpec = LocalPersonality.current.motion.defaultSpatial(),
        label = "grabberHeight",
    )
    val grabberColor by animateColorAsState(
        targetValue = if (isManga) colors.outline else colors.outlineVariant,
        animationSpec = LocalPersonality.current.motion.defaultEffects(),
        label = "grabberColor",
    )
    val grabberShape = if (isManga) RectangleShape else RoundedCornerShape(2.dp)

    Box(
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(width = grabberWidth, height = grabberHeight)
                    .background(grabberColor, grabberShape),
        )
    }
}

@Preview
@Composable
private fun ThemeOnboardingSheetPreview() {
    PersonalityPreview {
        ThemeOnboardingSheet(
            selectedPersonality = AppPersonality.MANGA,
            selectedAccent = AccentId.CRIMSON,
            onSelectPersonality = {},
            onSelectAccent = {},
            onConfirm = {},
            onSkip = {},
        )
    }
}
