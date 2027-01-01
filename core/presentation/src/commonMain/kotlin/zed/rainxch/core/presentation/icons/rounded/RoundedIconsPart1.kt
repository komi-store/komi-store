@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.rounded

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Rounded.ArrowDownward: ImageVector
    get() {
        val cached = cachedArrowDownward
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.ArrowDownward",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(11.0f, 5.0f),
                            PathNode.RelativeVerticalTo(11.17f),
                            PathNode.RelativeLineTo(-4.88f, -4.88f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0.0f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f),
                            PathNode.RelativeLineTo(6.59f, 6.59f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f),
                            PathNode.RelativeLineTo(6.59f, -6.59f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.LineTo(13.0f, 16.17f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedArrowDownward = built
        return built
    }

private var cachedArrowDownward: ImageVector? = null

val Icons.Rounded.ArrowUpward: ImageVector
    get() {
        val cached = cachedArrowUpward
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.ArrowUpward",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.0f, 19.0f),
                            PathNode.VerticalTo(7.83f),
                            PathNode.RelativeLineTo(4.88f, 4.88f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 1.03f, 0.39f, 1.42f, 0.0f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.RelativeLineTo(-6.59f, -6.59f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.RelativeLineTo(-6.6f, 6.58f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f),
                            PathNode.LineTo(11.0f, 7.83f),
                            PathNode.VerticalTo(19.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedArrowUpward = built
        return built
    }

private var cachedArrowUpward: ImageVector? = null

val Icons.Rounded.Cancel: ImageVector
    get() {
        val cached = cachedCancel
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.Cancel",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.CurveTo(6.47f, 2.0f, 2.0f, 6.47f, 2.0f, 12.0f),
                            PathNode.RelativeReflectiveCurveTo(4.47f, 10.0f, 10.0f, 10.0f),
                            PathNode.RelativeReflectiveCurveTo(10.0f, -4.47f, 10.0f, -10.0f),
                            PathNode.ReflectiveCurveTo(17.53f, 2.0f, 12.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(16.3f, 16.3f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -1.02f, 0.39f, -1.41f, 0.0f),
                            PathNode.LineTo(12.0f, 13.41f),
                            PathNode.LineTo(9.11f, 16.3f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -1.02f, 0.39f, -1.41f, 0.0f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.LineTo(10.59f, 12.0f),
                            PathNode.LineTo(7.7f, 9.11f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0.0f),
                            PathNode.LineTo(12.0f, 10.59f),
                            PathNode.RelativeLineTo(2.89f, -2.89f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 1.02f, -0.39f, 1.41f, 0.0f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 0.39f, 1.02f, 0.0f, 1.41f),
                            PathNode.LineTo(13.41f, 12.0f),
                            PathNode.RelativeLineTo(2.89f, 2.89f),
                            PathNode.RelativeCurveTo(0.38f, 0.38f, 0.38f, 1.02f, 0.0f, 1.41f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedCancel = built
        return built
    }

private var cachedCancel: ImageVector? = null

val Icons.Rounded.DeleteOutline: ImageVector
    get() {
        val cached = cachedDeleteOutline
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.DeleteOutline",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(6.0f, 19.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(18.0f, 9.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.LineTo(8.0f, 7.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.Close,
                            PathNode.MoveTo(9.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(6.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, -0.45f, 1.0f, -1.0f, 1.0f),
                            PathNode.LineTo(9.0f, 19.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, -0.45f, -1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-8.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.5f, 4.0f),
                            PathNode.RelativeLineTo(-0.71f, -0.71f),
                            PathNode.RelativeCurveTo(-0.18f, -0.18f, -0.44f, -0.29f, -0.7f, -0.29f),
                            PathNode.LineTo(9.91f, 3.0f),
                            PathNode.RelativeCurveTo(-0.26f, 0.0f, -0.52f, 0.11f, -0.7f, 0.29f),
                            PathNode.LineTo(8.5f, 4.0f),
                            PathNode.LineTo(6.0f, 4.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(-2.5f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedDeleteOutline = built
        return built
    }

private var cachedDeleteOutline: ImageVector? = null

val Icons.Rounded.Devices: ImageVector
    get() {
        val cached = cachedDevices
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.Devices",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.0f, 7.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, 0.45f, -1.0f, 1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(16.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.LineTo(4.0f, 4.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(11.0f),
                            PathNode.RelativeHorizontalTo(-0.5f),
                            PathNode.RelativeCurveTo(-0.83f, 0.0f, -1.5f, 0.67f, -1.5f, 1.5f),
                            PathNode.ReflectiveCurveTo(0.67f, 20.0f, 1.5f, 20.0f),
                            PathNode.LineTo(14.0f, 20.0f),
                            PathNode.RelativeVerticalTo(-3.0f),
                            PathNode.LineTo(4.0f, 17.0f),
                            PathNode.LineTo(4.0f, 7.0f),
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

val Icons.Rounded.FileDownload: ImageVector
    get() {
        val cached = cachedFileDownload
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.FileDownload",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.59f, 9.0f),
                            PathNode.HorizontalTo(15.0f),
                            PathNode.VerticalTo(4.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.CurveTo(9.45f, 3.0f, 9.0f, 3.45f, 9.0f, 4.0f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.HorizontalTo(7.41f),
                            PathNode.RelativeCurveTo(-0.89f, 0.0f, -1.34f, 1.08f, -0.71f, 1.71f),
                            PathNode.RelativeLineTo(4.59f, 4.59f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f),
                            PathNode.RelativeLineTo(4.59f, -4.59f),
                            PathNode.CurveTo(17.92f, 10.08f, 17.48f, 9.0f, 16.59f, 9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(5.0f, 19.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.HorizontalTo(6.0f),
                            PathNode.CurveTo(5.45f, 18.0f, 5.0f, 18.45f, 5.0f, 19.0f),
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

val Icons.Rounded.FileUpload: ImageVector
    get() {
        val cached = cachedFileUpload
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.FileUpload",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(7.4f, 10.0f),
                            PathNode.RelativeHorizontalTo(1.59f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-5.0f),
                            PathNode.RelativeHorizontalTo(1.59f),
                            PathNode.RelativeCurveTo(0.89f, 0.0f, 1.34f, -1.08f, 0.71f, -1.71f),
                            PathNode.LineTo(12.7f, 3.7f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.LineTo(6.7f, 8.29f),
                            PathNode.CurveTo(6.07f, 8.92f, 6.51f, 10.0f, 7.4f, 10.0f),
                            PathNode.Close,
                            PathNode.MoveTo(5.0f, 19.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.HorizontalTo(6.0f),
                            PathNode.CurveTo(5.45f, 18.0f, 5.0f, 18.45f, 5.0f, 19.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFileUpload = built
        return built
    }

private var cachedFileUpload: ImageVector? = null

val Icons.Rounded.FilterAlt: ImageVector
    get() {
        val cached = cachedFilterAlt
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.FilterAlt",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.25f, 5.61f),
                            PathNode.CurveTo(6.57f, 8.59f, 10.0f, 13.0f, 10.0f, 13.0f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(0.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeVerticalTo(-5.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.0f, 3.43f, -4.41f, 5.75f, -7.39f),
                            PathNode.CurveTo(20.26f, 4.95f, 19.79f, 4.0f, 18.95f, 4.0f),
                            PathNode.HorizontalTo(5.04f),
                            PathNode.CurveTo(4.21f, 4.0f, 3.74f, 4.95f, 4.25f, 5.61f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFilterAlt = built
        return built
    }

private var cachedFilterAlt: ImageVector? = null
