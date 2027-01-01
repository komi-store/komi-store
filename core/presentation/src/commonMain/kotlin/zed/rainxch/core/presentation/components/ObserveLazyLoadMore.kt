package zed.rainxch.core.presentation.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

private const val DEFAULT_LOAD_MORE_PREFETCH_COUNT = 4

internal fun shouldTriggerLazyLoadMore(
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastVisibleBottomPx: Int?,
    viewportEndOffsetPx: Int,
    prefetchCount: Int,
    useFractionThreshold: Boolean = false,
    thresholdFraction: Float = 0.8f,
): Boolean =
    if (totalItemsCount <= 0 || lastVisibleIndex == null) {
        false
    } else {
        val hasEmptySpaceAtBottom =
            lastVisibleIndex == totalItemsCount - 1 &&
                lastVisibleBottomPx != null &&
                lastVisibleBottomPx < viewportEndOffsetPx
        val threshold =
            if (useFractionThreshold) {
                (totalItemsCount * thresholdFraction).toInt()
            } else {
                totalItemsCount - prefetchCount
            }
        lastVisibleIndex >= threshold || hasEmptySpaceAtBottom
    }

@Composable
fun ObserveLazyLoadMore(
    listState: LazyStaggeredGridState,
    enabled: Boolean,
    onLoadMore: () -> Unit,
    prefetchCount: Int = DEFAULT_LOAD_MORE_PREFETCH_COUNT,
    useFractionThreshold: Boolean = false,
    refreshKey: Any? = Unit,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    val shouldLoadMore by remember(listState, prefetchCount, useFractionThreshold) {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastItem = info.visibleItemsInfo.maxByOrNull { it.index }
            shouldTriggerLazyLoadMore(
                totalItemsCount = info.totalItemsCount,
                lastVisibleIndex = lastItem?.index,
                lastVisibleBottomPx = lastItem?.let { it.offset.y + it.size.height },
                viewportEndOffsetPx = info.viewportEndOffset,
                prefetchCount = prefetchCount,
                useFractionThreshold = useFractionThreshold,
            )
        }
    }
    LaunchedEffect(shouldLoadMore, enabled, refreshKey) {
        if (shouldLoadMore && enabled) currentOnLoadMore()
    }
}

@Composable
fun ObserveLazyLoadMore(
    listState: LazyListState,
    enabled: Boolean,
    onLoadMore: () -> Unit,
    prefetchCount: Int = DEFAULT_LOAD_MORE_PREFETCH_COUNT,
    useFractionThreshold: Boolean = false,
    refreshKey: Any? = Unit,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    val shouldLoadMore by remember(listState, prefetchCount, useFractionThreshold) {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastItem = info.visibleItemsInfo.lastOrNull()
            shouldTriggerLazyLoadMore(
                totalItemsCount = info.totalItemsCount,
                lastVisibleIndex = lastItem?.index,
                lastVisibleBottomPx = lastItem?.let { it.offset + it.size },
                viewportEndOffsetPx = info.viewportEndOffset,
                prefetchCount = prefetchCount,
                useFractionThreshold = useFractionThreshold,
            )
        }
    }
    LaunchedEffect(shouldLoadMore, enabled, refreshKey) {
        if (shouldLoadMore && enabled) currentOnLoadMore()
    }
}
