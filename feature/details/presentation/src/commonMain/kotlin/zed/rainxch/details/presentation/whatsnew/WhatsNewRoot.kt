package zed.rainxch.details.presentation.whatsnew

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mikepenz.markdown.compose.Markdown
import io.ktor.client.HttpClient
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import zed.rainxch.core.presentation.components.bars.KomiTopBar
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.buttons.KomiIconButton
import zed.rainxch.core.presentation.components.buttons.KomiIconButtonSize
import zed.rainxch.core.presentation.components.markdown.MarkdownImageTransformer
import zed.rainxch.core.presentation.components.markdown.githubStoreMarkdownComponents
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownColors
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownTypography
import zed.rainxch.core.presentation.components.progress.KomiLoadingIndicator
import zed.rainxch.core.presentation.components.scaffold.KomiScaffold
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.details.presentation.components.LanguagePicker
import zed.rainxch.details.presentation.components.TranslationCard
import zed.rainxch.details.presentation.model.SupportedLanguages
import zed.rainxch.details.presentation.model.WhatsNewReleaseUi
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.details_whats_new_screen_title
import zed.rainxch.githubstore.core.presentation.res.failed_to_load
import zed.rainxch.githubstore.core.presentation.res.no_release_notes
import zed.rainxch.githubstore.core.presentation.res.retry
import zed.rainxch.githubstore.core.presentation.res.translation_card_cancel
import zed.rainxch.githubstore.core.presentation.res.translation_card_change_language
import zed.rainxch.githubstore.core.presentation.res.translation_card_retry
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_original
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_translation
import zed.rainxch.githubstore.core.presentation.res.translation_card_subtitle_original
import zed.rainxch.githubstore.core.presentation.res.translation_card_subtitle_translated
import zed.rainxch.githubstore.core.presentation.res.translation_card_subtitle_translating
import zed.rainxch.githubstore.core.presentation.res.translation_card_title
import zed.rainxch.githubstore.core.presentation.res.translation_failed

@Composable
fun WhatsNewRoot(
    repositoryId: Long,
    owner: String,
    repo: String,
    sourceHost: String?,
    onNavigateBack: () -> Unit,
    viewModel: DetailsWhatsNewViewModel =
        koinViewModel {
            parametersOf(repositoryId, owner, repo, sourceHost)
        },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    WhatsNewScreen(
        state = state,
        onBack = onNavigateBack,
        onAction = viewModel::onAction,
    )
}

@Composable
private fun WhatsNewScreen(
    state: DetailsWhatsNewState,
    onBack: () -> Unit,
    onAction: (DetailsWhatsNewAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalPersonality.current.colors.isDark
    val probeClient = koinInject<HttpClient>(qualifier = named("test"))
    val imageTransformer = remember(probeClient) { MarkdownImageTransformer(probeClient) }
    val colors = rememberMarkdownColors()
    val typography = rememberMarkdownTypography()
    val components =
        remember(isDark, imageTransformer) {
            githubStoreMarkdownComponents(imageTransformer, isDark)
        }
    val personalityColors = LocalPersonality.current.colors
    val activeReleaseId = state.activeTranslationReleaseId
    val resolvedTranslationError =
        state.activeTranslationError?.let {
            stringResource(Res.string.translation_failed)
        }

    KomiScaffold(
        modifier = modifier,
        topBar = {
            KomiTopBar(
                onBack = onBack,
                title = state.repoName,
            )
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                state.isLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) { KomiLoadingIndicator() }
                }

                state.loadError != null -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            KomiText(
                                text = stringResource(Res.string.failed_to_load),
                                role = KomiTextRole.Body,
                                color = personalityColors.error,
                            )
                            KomiButton(
                                onClick = { onAction(DetailsWhatsNewAction.Retry) },
                                label = stringResource(Res.string.retry),
                                variant = KomiButtonVariant.Tonal,
                                size = KomiButtonSize.Sm,
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        item(key = "header") {
                            KomiText(
                                text = stringResource(Res.string.details_whats_new_screen_title),
                                role = KomiTextRole.ScreenTitle,
                                color = personalityColors.onBackground,
                            )
                        }

                        if (activeReleaseId != null) {
                            item(key = "translation_card") {
                                TranslationCard(
                                    state = state.translation.copy(error = resolvedTranslationError),
                                    deviceLanguageCode = state.deviceLanguageCode,
                                    onPickLanguage = {
                                        onAction(DetailsWhatsNewAction.ShowLanguagePicker(activeReleaseId))
                                    },
                                    onTranslate = { code ->
                                        onAction(DetailsWhatsNewAction.TranslateRelease(activeReleaseId, code))
                                    },
                                    onToggle = {
                                        onAction(DetailsWhatsNewAction.ToggleReleaseTranslation(activeReleaseId))
                                    },
                                    onCancel = {
                                        onAction(DetailsWhatsNewAction.ClearReleaseTranslation(activeReleaseId))
                                    },
                                )
                            }
                        }

                        items(items = state.releases, key = { it.id }) { release ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                ReleaseEntryHeader(
                                    release = release,
                                    defaultTargetLanguageCode =
                                        state.selectedTargetLanguageCode ?: state.deviceLanguageCode,
                                    onAction = onAction,
                                )

                                Spacer(Modifier.height(6.dp))

                                Markdown(
                                    content = release.body ?: stringResource(Res.string.no_release_notes),
                                    colors = colors,
                                    typography = typography,
                                    imageTransformer = imageTransformer,
                                    components = components,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val pickerReleaseId = state.languagePickerReleaseId ?: activeReleaseId
    val pickerRelease = state.releases.firstOrNull { it.id == pickerReleaseId }
    LanguagePicker(
        isVisible = state.isLanguagePickerVisible,
        query = state.languagePickerQuery,
        languages = state.filteredLanguages,
        selectedLanguageCode =
            pickerRelease?.translation?.targetLanguageCode
                ?: state.selectedTargetLanguageCode
                ?: state.deviceLanguageCode,
        deviceLanguageCode = state.deviceLanguageCode,
        onQueryChange = { query -> onAction(DetailsWhatsNewAction.OnLanguageQueryChange(query)) },
        onLanguageSelected = { lang ->
            onAction(DetailsWhatsNewAction.DismissLanguagePicker)
            pickerReleaseId?.let { id ->
                onAction(DetailsWhatsNewAction.TranslateRelease(id, lang.code))
            }
        },
        onDismiss = { onAction(DetailsWhatsNewAction.DismissLanguagePicker) },
    )
}

@Composable
private fun ReleaseEntryHeader(
    release: WhatsNewReleaseUi,
    defaultTargetLanguageCode: String,
    onAction: (DetailsWhatsNewAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val rowShape = RoundedCornerShape(LocalPersonality.current.shape.corner)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(rowShape)
                .border(
                    width = 1.dp,
                    color = colors.outline,
                    shape = rowShape,
                ).background(colors.surface)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KomiText(
                text = release.tagName,
                role = KomiTextRole.CardTitle,
                color = colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            KomiText(
                text = release.publishedDate,
                role = KomiTextRole.Caption,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }

        if (release.hasNotes) {
            ReleaseTranslationBar(
                release = release,
                defaultTargetLanguageCode = defaultTargetLanguageCode,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun ReleaseTranslationBar(
    release: WhatsNewReleaseUi,
    defaultTargetLanguageCode: String,
    onAction: (DetailsWhatsNewAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    val shape = LocalPersonality.current.shape
    val translation = release.translation
    val effectiveTargetCode = translation.targetLanguageCode ?: defaultTargetLanguageCode
    val effectiveTargetName =
        translation.targetLanguageDisplayName
            ?: SupportedLanguages.all.firstOrNull { it.code == effectiveTargetCode }?.displayName
            ?: effectiveTargetCode

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                translation.isTranslating -> {
                    KomiText(
                        text = stringResource(Res.string.translation_card_subtitle_translating),
                        role = KomiTextRole.Caption,
                        color = colors.onSurfaceVariant,
                    )
                    KomiButton(
                        onClick = { onAction(DetailsWhatsNewAction.ClearReleaseTranslation(release.id)) },
                        label = stringResource(Res.string.translation_card_cancel),
                        variant = KomiButtonVariant.Outline,
                        size = KomiButtonSize.Sm,
                        loading = true,
                    )
                }

                translation.translatedText != null -> {
                    val statusText =
                        if (translation.isShowingTranslation) {
                            stringResource(Res.string.translation_card_subtitle_translated, effectiveTargetName)
                        } else {
                            stringResource(Res.string.translation_card_subtitle_original)
                        }
                    KomiText(
                        text = statusText,
                        role = KomiTextRole.Caption,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KomiButton(
                            onClick = { onAction(DetailsWhatsNewAction.ToggleReleaseTranslation(release.id)) },
                            label =
                                if (translation.isShowingTranslation) {
                                    stringResource(Res.string.translation_card_show_original)
                                } else {
                                    stringResource(Res.string.translation_card_show_translation)
                                },
                            variant = KomiButtonVariant.Tonal,
                            size = KomiButtonSize.Sm,
                        )
                        KomiIconButton(
                            icon = Icons.Outlined.Language,
                            contentDescription = stringResource(Res.string.translation_card_change_language),
                            onClick = { onAction(DetailsWhatsNewAction.ShowLanguagePicker(release.id)) },
                            variant = KomiButtonVariant.Text,
                            size = KomiIconButtonSize.Sm,
                        )
                    }
                }

                else -> {
                    KomiButton(
                        onClick = { onAction(DetailsWhatsNewAction.ShowLanguagePicker(release.id)) },
                        label = effectiveTargetName,
                        variant = KomiButtonVariant.Text,
                        size = KomiButtonSize.Sm,
                        leadingIcon = Icons.Outlined.Language,
                        trailingIcon = Icons.Default.ExpandMore,
                    )
                    KomiButton(
                        onClick = {
                            onAction(DetailsWhatsNewAction.TranslateRelease(release.id, effectiveTargetCode))
                        },
                        label = stringResource(Res.string.translation_card_title),
                        variant = KomiButtonVariant.Tonal,
                        size = KomiButtonSize.Sm,
                        leadingIcon = Icons.Outlined.Translate,
                    )
                }
            }
        }

        if (release.translationError != null) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(shape.corner))
                        .background(colors.error)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KomiText(
                    text = stringResource(Res.string.translation_failed),
                    role = KomiTextRole.Body,
                    color = colors.onError,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                KomiText(
                    text = stringResource(Res.string.translation_card_retry),
                    role = KomiTextRole.Overline,
                    color = colors.onError,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(shape.cornerSmall))
                            .clickable {
                                onAction(DetailsWhatsNewAction.TranslateRelease(release.id, effectiveTargetCode))
                            }.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}
