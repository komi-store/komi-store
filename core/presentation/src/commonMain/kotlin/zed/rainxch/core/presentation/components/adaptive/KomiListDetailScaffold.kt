package zed.rainxch.core.presentation.components.adaptive

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.layout.PaneExpansionAnchor
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.rememberPaneExpansionState
import androidx.compose.material3.adaptive.navigation.BackNavigationBehavior
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import zed.rainxch.core.presentation.components.bars.LocalTabCardSlot
import zed.rainxch.core.presentation.icons.outlined.OpenInBrowser
import zed.rainxch.core.presentation.locals.LocalPersonality

private const val INITIAL_LIST_PROPORTION = 0.46f
private const val INITIAL_ANCHOR_INDEX = 1
private val MinListPaneWidth = 340.dp
private val MinDetailPaneWidth = 360.dp
private val DragHandleSpacerWidth = 10.dp
private val DragHandleTouchTarget = 24.dp

private val DefaultPaneExpansionAnchors =
    listOf(
        PaneExpansionAnchor.Offset.fromStart(MinListPaneWidth),
        PaneExpansionAnchor.Proportion(INITIAL_LIST_PROPORTION),
        PaneExpansionAnchor.Offset.fromEnd(MinDetailPaneWidth),
    )

@Stable
interface KomiListDetailActions {
    val isDetailFullScreen: Boolean

    fun selectDetail(args: AdaptiveDetailArgs)

    fun navigateBack()

    fun clearDetail()
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun KomiListDetailScaffold(
    emptyPaneTitle: String,
    emptyPaneSubtitle: String,
    onDetailFullScreenChange: (Boolean) -> Unit,
    list: @Composable (actions: KomiListDetailActions) -> Unit,
    detail: @Composable (args: AdaptiveDetailArgs, actions: KomiListDetailActions) -> Unit,
    modifier: Modifier = Modifier,
) {
    val baseDirective = calculatePaneScaffoldDirective(currentWindowAdaptiveInfoV2())
    val directive =
        remember(baseDirective) {
            baseDirective.copy(
                horizontalPartitionSpacerSize =
                    if (baseDirective.maxHorizontalPartitions > 1) DragHandleSpacerWidth else 0.dp,
            )
        }
    val navigator = rememberListDetailPaneScaffoldNavigator<String>(scaffoldDirective = directive)
    val expansionState =
        rememberPaneExpansionState(
            keyProvider = navigator.scaffoldValue,
            anchors = DefaultPaneExpansionAnchors,
            initialAnchoredIndex = INITIAL_ANCHOR_INDEX,
        )
    val scope = rememberCoroutineScope()
    val detailKey = navigator.currentDestination?.contentKey
    val detailArgs = detailKey?.let(::decodeAdaptiveDetailArgs)
    val detailPaneViewModel = viewModel { DetailPaneViewModel() }
    LaunchedEffect(detailKey) {
        detailPaneViewModel.keepOnly(detailKey)
    }
    val isDetailFullScreen =
        navigator.scaffoldValue[ListDetailPaneScaffoldRole.Detail] == PaneAdaptedValue.Expanded &&
            navigator.scaffoldValue[ListDetailPaneScaffoldRole.List] == PaneAdaptedValue.Hidden

    val currentOnDetailFullScreenChange by rememberUpdatedState(onDetailFullScreenChange)
    LaunchedEffect(isDetailFullScreen) {
        currentOnDetailFullScreenChange(isDetailFullScreen)
    }
    DisposableEffect(Unit) {
        onDispose { currentOnDetailFullScreenChange(false) }
    }

    PlatformPredictiveBackHandler(enabled = isDetailFullScreen) { progress ->
        try {
            progress.collect { fraction ->
                navigator.seekBack(BackNavigationBehavior.PopUntilContentChange, fraction)
            }
            val _ = navigator.navigateBack(BackNavigationBehavior.PopUntilContentChange)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                navigator.seekBack(BackNavigationBehavior.PopUntilContentChange, 0f)
            }
            throw ce
        }
    }

    val currentIsDetailFullScreen by rememberUpdatedState(isDetailFullScreen)
    val actions =
        remember(navigator, scope) {
            object : KomiListDetailActions {
                override val isDetailFullScreen: Boolean
                    get() = currentIsDetailFullScreen

                override fun selectDetail(args: AdaptiveDetailArgs) {
                    scope.launch {
                        navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, args.encodeToRouteKey())
                    }
                }

                override fun navigateBack() {
                    scope.launch {
                        val _ = navigator.navigateBack(BackNavigationBehavior.PopUntilContentChange)
                    }
                }

                override fun clearDetail() {
                    scope.launch {
                        while (
                            navigator.currentDestination?.contentKey != null &&
                            navigator.canNavigateBack(BackNavigationBehavior.PopLatest)
                        ) {
                            val _ = navigator.navigateBack(BackNavigationBehavior.PopLatest)
                        }
                    }
                }
            }
        }

    val listPaneFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        val _ = runCatching { listPaneFocus.requestFocus() }
    }

    ListDetailPaneScaffold(
        directive = navigator.scaffoldDirective,
        scaffoldState = navigator.scaffoldState,
        modifier = modifier.fillMaxSize(),
        paneExpansionState = expansionState,
        listPane = {
            AnimatedPane(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .focusRequester(listPaneFocus)
                            .focusable(),
                ) {
                    list(actions)
                }
            }
        },
        detailPane = {
            AnimatedPane(modifier = Modifier.fillMaxSize()) {
                if (detailKey == null || detailArgs == null) {
                    EmptyDetailPlaceholder(
                        title = emptyPaneTitle,
                        subtitle = emptyPaneSubtitle,
                    )
                } else {
                    key(detailKey) {
                        CompositionLocalProvider(
                            LocalTabCardSlot provides null,
                            LocalViewModelStoreOwner provides detailPaneViewModel.ownerOf(detailKey),
                        ) {
                            detail(detailArgs, actions)
                        }
                    }
                }
            }
        },
        paneExpansionDragHandle = { state ->
            val interactionSource = remember { MutableInteractionSource() }
            val isDragging by interactionSource.collectIsDraggedAsState()
            PaneResizeHandle(
                active = isDragging,
                modifier =
                    Modifier
                        .paneExpansionDraggable(
                            state = state,
                            minTouchTargetSize = DragHandleTouchTarget,
                            interactionSource = interactionSource,
                        ),
            )
        },
    )
}

@Composable
private fun PaneResizeHandle(
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    Box(
        modifier =
            modifier
                .fillMaxHeight()
                .width(DragHandleSpacerWidth)
                .pointerHoverIcon(PointerIcon.Crosshair),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .width(1.dp)
                    .background(colors.divider),
        )
        Box(
            modifier =
                Modifier
                    .width(4.dp)
                    .height(36.dp)
                    .clip(CircleShape)
                    .background(if (active) colors.primary else colors.outlineVariant),
        )
    }
}

@Composable
private fun EmptyDetailPlaceholder(
    title: String,
    subtitle: String,
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(32.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.OpenInBrowser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}
