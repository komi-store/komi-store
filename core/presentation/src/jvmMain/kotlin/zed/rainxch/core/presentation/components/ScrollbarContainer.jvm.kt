package zed.rainxch.core.presentation.components

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridLayoutInfo
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
actual fun ScrollbarContainer(
    listState: LazyListState,
    enabled: Boolean,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    ScrollbarContainerShell(
        enabled = enabled,
        scrollbar = {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.fillMaxHeight().align(Alignment.CenterEnd),
                style = scrollbarStyle(),
            )
        },
        modifier = modifier,
        content = content,
    )
}

@Composable
actual fun ScrollbarContainer(
    gridState: LazyStaggeredGridState,
    enabled: Boolean,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    ScrollbarContainerShell(
        enabled = enabled,
        scrollbar = {
            VerticalScrollbar(
                adapter = remember(gridState) { StaggeredGridScrollbarAdapter(gridState) },
                modifier = Modifier.fillMaxHeight().align(Alignment.CenterEnd),
                style = scrollbarStyle(),
            )
        },
        modifier = modifier,
        content = content,
    )
}

@Composable
private fun ScrollbarContainerShell(
    enabled: Boolean,
    scrollbar: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier = if (enabled) modifier.padding(start = 8.dp) else modifier) {
        content()
        if (enabled) scrollbar()
    }
}

@Composable
private fun scrollbarStyle(): androidx.compose.foundation.ScrollbarStyle =
    LocalScrollbarStyle.current.copy(
        shape = RoundedCornerShape(32.dp),
        unhoverColor = MaterialTheme.colorScheme.onSurface,
        hoverColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )

private class StaggeredGridScrollbarAdapter(
    private val gridState: LazyStaggeredGridState,
) : ScrollbarAdapter {
    private var cachedLayoutInfo: LazyStaggeredGridLayoutInfo? = null
    private var cachedContentSize = 0.0

    private fun estimatedContentSize(): Double {
        val info = gridState.layoutInfo
        if (info === cachedLayoutInfo) return cachedContentSize
        val size = estimateStaggeredGridContentSize(info)
        cachedLayoutInfo = info
        cachedContentSize = size
        return size
    }

    private val averageItemSize: Double
        get() {
            val count = gridState.layoutInfo.totalItemsCount
            return if (count > 0) estimatedContentSize() / count else 0.0
        }

    override val scrollOffset: Double
        get() {
            val first = gridState.layoutInfo.visibleItemsInfo.firstOrNull() ?: return 0.0
            return (first.index * averageItemSize - first.offset.y).coerceAtLeast(0.0)
        }

    override val contentSize: Double
        get() = estimatedContentSize()

    override val viewportSize: Double
        get() =
            gridState.layoutInfo.viewportSize.height
                .toDouble()

    override suspend fun scrollTo(scrollOffset: Double) {
        val itemSize = averageItemSize
        val totalItems = gridState.layoutInfo.totalItemsCount
        if (itemSize <= 0.0 || totalItems <= 0) return
        val maxOffset = (contentSize - viewportSize).coerceAtLeast(0.0)
        val clampedOffset = scrollOffset.coerceIn(0.0, maxOffset)
        val targetIndex = (clampedOffset / itemSize).toInt().coerceIn(0, totalItems - 1)
        gridState.scrollToItem(targetIndex)
        val remainder = clampedOffset - targetIndex * itemSize
        if (remainder != 0.0) {
            gridState.dispatchRawDelta(remainder.toFloat())
        }
    }
}

private fun estimateStaggeredGridContentSize(layoutInfo: LazyStaggeredGridLayoutInfo): Double {
    val visibleItems = layoutInfo.visibleItemsInfo
    return if (layoutInfo.totalItemsCount == 0 || visibleItems.isEmpty()) {
        0.0
    } else {
        val avgHeight = visibleItems.map { it.size.height }.average()
        val laneCount = maxOf(visibleItems.maxOf { it.lane + 1 }, 1)
        val rows = (layoutInfo.totalItemsCount + laneCount - 1) / laneCount
        rows * avgHeight + layoutInfo.beforeContentPadding + layoutInfo.afterContentPadding
    }
}
