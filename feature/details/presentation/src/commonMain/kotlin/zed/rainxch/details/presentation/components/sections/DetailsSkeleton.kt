package zed.rainxch.details.presentation.components.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import zed.rainxch.core.presentation.components.surfaces.KomiSurface
import zed.rainxch.core.presentation.components.surfaces.KomiSurfaceElevation
import zed.rainxch.core.presentation.locals.LocalPersonality

private const val SKELETON_LINE_COUNT = 4
private const val LAST_SKELETON_LINE = 3

fun LazyListScope.detailsSkeleton() {
    item(key = "details-skeleton-header") {
        SkeletonSurface {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SkeletonBlock(height = 56.dp)
                SkeletonBlock(height = 20.dp, widthFraction = 0.7f)
                SkeletonBlock(height = 16.dp, widthFraction = 0.45f)
            }
        }
    }
    item(key = "details-skeleton-actions") {
        SkeletonSurface {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SkeletonBlock(height = 48.dp)
                SkeletonBlock(height = 28.dp, widthFraction = 0.8f)
            }
        }
    }
    item(key = "details-skeleton-content") {
        SkeletonSurface {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                repeat(SKELETON_LINE_COUNT) {
                    SkeletonBlock(height = 16.dp, widthFraction = if (it == LAST_SKELETON_LINE) 0.55f else 0.95f)
                }
            }
        }
    }
}

@Composable
private fun SkeletonSurface(content: @Composable () -> Unit) {
    KomiSurface(
        modifier = Modifier.fillMaxWidth(),
        elevation = KomiSurfaceElevation.Flat,
        contentPadding = PaddingValues(16.dp),
    ) {
        content()
    }
}

@Composable
private fun SkeletonBlock(
    height: androidx.compose.ui.unit.Dp,
    widthFraction: Float = 1f,
) {
    val colors = LocalPersonality.current.colors
    androidx.compose.foundation.layout.Box(
        modifier =
            Modifier
                .fillMaxWidth(widthFraction)
                .height(height)
                .background(colors.surfaceVariant, RoundedCornerShape(8.dp)),
    )
}
