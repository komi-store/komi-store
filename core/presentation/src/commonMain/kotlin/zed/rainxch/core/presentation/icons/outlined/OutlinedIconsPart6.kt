@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Outlined.Visibility: ImageVector
    get() {
        val cached = cachedVisibility
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Visibility",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 6.0f),
                            PathNode.RelativeCurveTo(3.79f, 0.0f, 7.17f, 2.13f, 8.82f, 5.5f),
                            PathNode.CurveTo(19.17f, 14.87f, 15.79f, 17.0f, 12.0f, 17.0f),
                            PathNode.RelativeReflectiveCurveTo(-7.17f, -2.13f, -8.82f, -5.5f),
                            PathNode.CurveTo(4.83f, 8.13f, 8.21f, 6.0f, 12.0f, 6.0f),
                            PathNode.RelativeMoveTo(0.0f, -2.0f),
                            PathNode.CurveTo(7.0f, 4.0f, 2.73f, 7.11f, 1.0f, 11.5f),
                            PathNode.CurveTo(2.73f, 15.89f, 7.0f, 19.0f, 12.0f, 19.0f),
                            PathNode.RelativeReflectiveCurveTo(9.27f, -3.11f, 11.0f, -7.5f),
                            PathNode.CurveTo(21.27f, 7.11f, 17.0f, 4.0f, 12.0f, 4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 9.0f),
                            PathNode.RelativeCurveTo(1.38f, 0.0f, 2.5f, 1.12f, 2.5f, 2.5f),
                            PathNode.ReflectiveCurveTo(13.38f, 14.0f, 12.0f, 14.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.5f, -1.12f, -2.5f, -2.5f),
                            PathNode.ReflectiveCurveTo(10.62f, 9.0f, 12.0f, 9.0f),
                            PathNode.RelativeMoveTo(0.0f, -2.0f),
                            PathNode.RelativeCurveTo(-2.48f, 0.0f, -4.5f, 2.02f, -4.5f, 4.5f),
                            PathNode.ReflectiveCurveTo(9.52f, 16.0f, 12.0f, 16.0f),
                            PathNode.RelativeReflectiveCurveTo(4.5f, -2.02f, 4.5f, -4.5f),
                            PathNode.ReflectiveCurveTo(14.48f, 7.0f, 12.0f, 7.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVisibility = built
        return built
    }

private var cachedVisibility: ImageVector? = null

val Icons.Outlined.Wallpaper: ImageVector
    get() {
        val cached = cachedWallpaper
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Wallpaper",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.LineTo(11.0f, 2.0f),
                            PathNode.LineTo(4.0f, 2.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.LineTo(4.0f, 4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 13.0f),
                            PathNode.RelativeLineTo(-4.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeLineTo(-3.0f, -4.0f),
                            PathNode.RelativeLineTo(-2.03f, 2.71f),
                            PathNode.LineTo(10.0f, 13.0f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 8.5f),
                            PathNode.RelativeCurveTo(0.0f, -0.83f, -0.67f, -1.5f, -1.5f, -1.5f),
                            PathNode.ReflectiveCurveTo(14.0f, 7.67f, 14.0f, 8.5f),
                            PathNode.RelativeReflectiveCurveTo(0.67f, 1.5f, 1.5f, 1.5f),
                            PathNode.ReflectiveCurveTo(17.0f, 9.33f, 17.0f, 8.5f),
                            PathNode.Close,
                            PathNode.MoveTo(20.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(-7.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.LineTo(22.0f, 4.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(20.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(-7.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeVerticalTo(-7.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(4.0f, 13.0f),
                            PathNode.LineTo(2.0f, 13.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(4.0f, 20.0f),
                            PathNode.RelativeVerticalTo(-7.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedWallpaper = built
        return built
    }

private var cachedWallpaper: ImageVector? = null

val Icons.Outlined.WarningAmber: ImageVector
    get() {
        val cached = cachedWarningAmber
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.WarningAmber",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 5.99f),
                            PathNode.LineTo(19.53f, 19.0f),
                            PathNode.LineTo(4.47f, 19.0f),
                            PathNode.LineTo(12.0f, 5.99f),
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.LineTo(1.0f, 21.0f),
                            PathNode.RelativeHorizontalTo(22.0f),
                            PathNode.LineTo(12.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 16.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 10.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedWarningAmber = built
        return built
    }

private var cachedWarningAmber: ImageVector? = null
