@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.automirrored.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.AutoMirrored.Outlined.CallSplit: ImageVector
    get() {
        val cached = cachedCallSplit
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Outlined.CallSplit",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                    autoMirror = true,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(14.0f, 4.0f),
                            PathNode.RelativeLineTo(2.29f, 2.29f),
                            PathNode.RelativeLineTo(-2.88f, 2.88f),
                            PathNode.RelativeLineTo(1.42f, 1.42f),
                            PathNode.RelativeLineTo(2.88f, -2.88f),
                            PathNode.LineTo(20.0f, 10.0f),
                            PathNode.LineTo(20.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-6.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 4.0f),
                            PathNode.LineTo(4.0f, 4.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeLineTo(2.29f, -2.29f),
                            PathNode.RelativeLineTo(4.71f, 4.7f),
                            PathNode.LineTo(11.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-8.41f),
                            PathNode.RelativeLineTo(-5.29f, -5.3f),
                            PathNode.LineTo(10.0f, 4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedCallSplit = built
        return built
    }

private var cachedCallSplit: ImageVector? = null

val Icons.AutoMirrored.Outlined.MenuBook: ImageVector
    get() {
        val cached = cachedMenuBook
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Outlined.MenuBook",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                    autoMirror = true,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(21.0f, 5.0f),
                            PathNode.RelativeCurveTo(-1.11f, -0.35f, -2.33f, -0.5f, -3.5f, -0.5f),
                            PathNode.RelativeCurveTo(-1.95f, 0.0f, -4.05f, 0.4f, -5.5f, 1.5f),
                            PathNode.RelativeCurveTo(-1.45f, -1.1f, -3.55f, -1.5f, -5.5f, -1.5f),
                            PathNode.ReflectiveCurveTo(2.45f, 4.9f, 1.0f, 6.0f),
                            PathNode.RelativeVerticalTo(14.65f),
                            PathNode.RelativeCurveTo(0.0f, 0.25f, 0.25f, 0.5f, 0.5f, 0.5f),
                            PathNode.RelativeCurveTo(0.1f, 0.0f, 0.15f, -0.05f, 0.25f, -0.05f),
                            PathNode.CurveTo(3.1f, 20.45f, 5.05f, 20.0f, 6.5f, 20.0f),
                            PathNode.RelativeCurveTo(1.95f, 0.0f, 4.05f, 0.4f, 5.5f, 1.5f),
                            PathNode.RelativeCurveTo(1.35f, -0.85f, 3.8f, -1.5f, 5.5f, -1.5f),
                            PathNode.RelativeCurveTo(1.65f, 0.0f, 3.35f, 0.3f, 4.75f, 1.05f),
                            PathNode.RelativeCurveTo(0.1f, 0.05f, 0.15f, 0.05f, 0.25f, 0.05f),
                            PathNode.RelativeCurveTo(0.25f, 0.0f, 0.5f, -0.25f, 0.5f, -0.5f),
                            PathNode.VerticalTo(6.0f),
                            PathNode.CurveTo(22.4f, 5.55f, 21.75f, 5.25f, 21.0f, 5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(21.0f, 18.5f),
                            PathNode.RelativeCurveTo(-1.1f, -0.35f, -2.3f, -0.5f, -3.5f, -0.5f),
                            PathNode.RelativeCurveTo(-1.7f, 0.0f, -4.15f, 0.65f, -5.5f, 1.5f),
                            PathNode.VerticalTo(8.0f),
                            PathNode.RelativeCurveTo(1.35f, -0.85f, 3.8f, -1.5f, 5.5f, -1.5f),
                            PathNode.RelativeCurveTo(1.2f, 0.0f, 2.4f, 0.15f, 3.5f, 0.5f),
                            PathNode.VerticalTo(18.5f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.5f, 10.5f),
                            PathNode.RelativeCurveTo(0.88f, 0.0f, 1.73f, 0.09f, 2.5f, 0.26f),
                            PathNode.VerticalTo(9.24f),
                            PathNode.CurveTo(19.21f, 9.09f, 18.36f, 9.0f, 17.5f, 9.0f),
                            PathNode.RelativeCurveTo(-1.7f, 0.0f, -3.24f, 0.29f, -4.5f, 0.83f),
                            PathNode.RelativeVerticalTo(1.66f),
                            PathNode.CurveTo(14.13f, 10.85f, 15.7f, 10.5f, 17.5f, 10.5f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.0f, 12.49f),
                            PathNode.RelativeVerticalTo(1.66f),
                            PathNode.RelativeCurveTo(1.13f, -0.64f, 2.7f, -0.99f, 4.5f, -0.99f),
                            PathNode.RelativeCurveTo(0.88f, 0.0f, 1.73f, 0.09f, 2.5f, 0.26f),
                            PathNode.VerticalTo(11.9f),
                            PathNode.RelativeCurveTo(-0.79f, -0.15f, -1.64f, -0.24f, -2.5f, -0.24f),
                            PathNode.CurveTo(15.8f, 11.66f, 14.26f, 11.96f, 13.0f, 12.49f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.5f, 14.33f),
                            PathNode.RelativeCurveTo(-1.7f, 0.0f, -3.24f, 0.29f, -4.5f, 0.83f),
                            PathNode.RelativeVerticalTo(1.66f),
                            PathNode.RelativeCurveTo(1.13f, -0.64f, 2.7f, -0.99f, 4.5f, -0.99f),
                            PathNode.RelativeCurveTo(0.88f, 0.0f, 1.73f, 0.09f, 2.5f, 0.26f),
                            PathNode.RelativeVerticalTo(-1.52f),
                            PathNode.CurveTo(19.21f, 14.41f, 18.36f, 14.33f, 17.5f, 14.33f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedMenuBook = built
        return built
    }

private var cachedMenuBook: ImageVector? = null

val Icons.AutoMirrored.Outlined.OpenInNew: ImageVector
    get() {
        val cached = cachedOpenInNew
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Outlined.OpenInNew",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                    autoMirror = true,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.0f, 19.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.RelativeCurveTo(-1.11f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.89f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeVerticalTo(-7.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 3.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(3.59f),
                            PathNode.RelativeLineTo(-9.83f, 9.83f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.LineTo(19.0f, 6.41f),
                            PathNode.VerticalTo(10.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.RelativeHorizontalTo(-7.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedOpenInNew = built
        return built
    }

private var cachedOpenInNew: ImageVector? = null
