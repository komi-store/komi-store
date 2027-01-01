@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Outlined.Description: ImageVector
    get() {
        val cached = cachedDescription
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Description",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(8.0f, 16.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(8.0f, 18.0f),
                            PathNode.Close,
                            PathNode.MoveTo(8.0f, 12.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(8.0f, 14.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 2.0f),
                            PathNode.LineTo(6.0f, 2.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(16.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.89f, 2.0f, 1.99f, 2.0f),
                            PathNode.LineTo(18.0f, 22.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(20.0f, 8.0f),
                            PathNode.RelativeLineTo(-6.0f, -6.0f),
                            PathNode.Close,
                            PathNode.MoveTo(18.0f, 20.0f),
                            PathNode.LineTo(6.0f, 20.0f),
                            PathNode.LineTo(6.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.RelativeHorizontalTo(5.0f),
                            PathNode.RelativeVerticalTo(11.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedDescription = built
        return built
    }

private var cachedDescription: ImageVector? = null

val Icons.Outlined.Devices: ImageVector
    get() {
        val cached = cachedDevices
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Devices",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.0f, 6.0f),
                            PathNode.RelativeHorizontalTo(18.0f),
                            PathNode.LineTo(22.0f, 4.0f),
                            PathNode.LineTo(4.0f, 4.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(11.0f),
                            PathNode.LineTo(0.0f, 17.0f),
                            PathNode.RelativeVerticalTo(3.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeVerticalTo(-3.0f),
                            PathNode.LineTo(4.0f, 17.0f),
                            PathNode.LineTo(4.0f, 6.0f),
                            PathNode.Close,
                            PathNode.MoveTo(23.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(-6.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(6.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.LineTo(24.0f, 9.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.Close,
                            PathNode.MoveTo(22.0f, 17.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-7.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedDevices = built
        return built
    }

private var cachedDevices: ImageVector? = null

val Icons.Outlined.Download: ImageVector
    get() {
        val cached = cachedDownload
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Download",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(15.0f, 3.0f),
                            PathNode.LineTo(9.0f, 3.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.LineTo(5.0f, 9.0f),
                            PathNode.RelativeLineTo(7.0f, 7.0f),
                            PathNode.RelativeLineTo(7.0f, -7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 11.0f),
                            PathNode.LineTo(11.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(1.17f),
                            PathNode.LineTo(12.0f, 13.17f),
                            PathNode.LineTo(9.83f, 11.0f),
                            PathNode.LineTo(11.0f, 11.0f),
                            PathNode.Close,
                            PathNode.MoveTo(5.0f, 18.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(5.0f, 20.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedDownload = built
        return built
    }

private var cachedDownload: ImageVector? = null

val Icons.Outlined.ErrorOutline: ImageVector
    get() {
        val cached = cachedErrorOutline
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.ErrorOutline",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(11.0f, 15.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.LineTo(11.0f, 7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.99f, 2.0f),
                            PathNode.CurveTo(6.47f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f),
                            PathNode.RelativeReflectiveCurveTo(4.47f, 10.0f, 9.99f, 10.0f),
                            PathNode.CurveTo(17.52f, 22.0f, 22.0f, 17.52f, 22.0f, 12.0f),
                            PathNode.ReflectiveCurveTo(17.52f, 2.0f, 11.99f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 20.0f),
                            PathNode.RelativeCurveTo(-4.42f, 0.0f, -8.0f, -3.58f, -8.0f, -8.0f),
                            PathNode.RelativeReflectiveCurveTo(3.58f, -8.0f, 8.0f, -8.0f),
                            PathNode.RelativeReflectiveCurveTo(8.0f, 3.58f, 8.0f, 8.0f),
                            PathNode.RelativeReflectiveCurveTo(-3.58f, 8.0f, -8.0f, 8.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedErrorOutline = built
        return built
    }

private var cachedErrorOutline: ImageVector? = null

val Icons.Outlined.ExpandLess: ImageVector
    get() {
        val cached = cachedExpandLess
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.ExpandLess",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 8.0f),
                            PathNode.RelativeLineTo(-6.0f, 6.0f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.LineTo(12.0f, 10.83f),
                            PathNode.RelativeLineTo(4.59f, 4.58f),
                            PathNode.LineTo(18.0f, 14.0f),
                            PathNode.RelativeLineTo(-6.0f, -6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExpandLess = built
        return built
    }

private var cachedExpandLess: ImageVector? = null

val Icons.Outlined.ExpandMore: ImageVector
    get() {
        val cached = cachedExpandMore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.ExpandMore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.59f, 8.59f),
                            PathNode.LineTo(12.0f, 13.17f),
                            PathNode.LineTo(7.41f, 8.59f),
                            PathNode.LineTo(6.0f, 10.0f),
                            PathNode.RelativeLineTo(6.0f, 6.0f),
                            PathNode.RelativeLineTo(6.0f, -6.0f),
                            PathNode.RelativeLineTo(-1.41f, -1.41f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExpandMore = built
        return built
    }

private var cachedExpandMore: ImageVector? = null

val Icons.Outlined.Explore: ImageVector
    get() {
        val cached = cachedExplore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Explore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.CurveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f),
                            PathNode.RelativeReflectiveCurveTo(4.48f, 10.0f, 10.0f, 10.0f),
                            PathNode.RelativeReflectiveCurveTo(10.0f, -4.48f, 10.0f, -10.0f),
                            PathNode.ReflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 20.0f),
                            PathNode.RelativeCurveTo(-4.41f, 0.0f, -8.0f, -3.59f, -8.0f, -8.0f),
                            PathNode.RelativeReflectiveCurveTo(3.59f, -8.0f, 8.0f, -8.0f),
                            PathNode.RelativeReflectiveCurveTo(8.0f, 3.59f, 8.0f, 8.0f),
                            PathNode.RelativeReflectiveCurveTo(-3.59f, 8.0f, -8.0f, 8.0f),
                            PathNode.Close,
                            PathNode.MoveTo(6.5f, 17.5f),
                            PathNode.RelativeLineTo(7.51f, -3.49f),
                            PathNode.LineTo(17.5f, 6.5f),
                            PathNode.LineTo(9.99f, 9.99f),
                            PathNode.LineTo(6.5f, 17.5f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 10.9f),
                            PathNode.RelativeCurveTo(0.61f, 0.0f, 1.1f, 0.49f, 1.1f, 1.1f),
                            PathNode.RelativeReflectiveCurveTo(-0.49f, 1.1f, -1.1f, 1.1f),
                            PathNode.RelativeReflectiveCurveTo(-1.1f, -0.49f, -1.1f, -1.1f),
                            PathNode.RelativeReflectiveCurveTo(0.49f, -1.1f, 1.1f, -1.1f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExplore = built
        return built
    }

private var cachedExplore: ImageVector? = null

val Icons.Outlined.FileDownload: ImageVector
    get() {
        val cached = cachedFileDownload
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.FileDownload",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(18.0f, 15.0f),
                            PathNode.RelativeVerticalTo(3.0f),
                            PathNode.HorizontalTo(6.0f),
                            PathNode.RelativeVerticalTo(-3.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(3.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeVerticalTo(-3.0f),
                            PathNode.HorizontalTo(18.0f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 11.0f),
                            PathNode.RelativeLineTo(-1.41f, -1.41f),
                            PathNode.LineTo(13.0f, 12.17f),
                            PathNode.VerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(8.17f),
                            PathNode.LineTo(8.41f, 9.59f),
                            PathNode.LineTo(7.0f, 11.0f),
                            PathNode.RelativeLineTo(5.0f, 5.0f),
                            PathNode.LineTo(17.0f, 11.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFileDownload = built
        return built
    }

private var cachedFileDownload: ImageVector? = null
