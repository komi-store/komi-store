@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.automirrored.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.AutoMirrored.Filled.CallSplit: ImageVector
    get() {
        val cached = cachedCallSplit
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Filled.CallSplit",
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

val Icons.AutoMirrored.Filled.Logout: ImageVector
    get() {
        val cached = cachedLogout
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Filled.Logout",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                    autoMirror = true,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 7.0f),
                            PathNode.RelativeLineTo(-1.41f, 1.41f),
                            PathNode.LineTo(18.17f, 11.0f),
                            PathNode.HorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(10.17f),
                            PathNode.RelativeLineTo(-2.58f, 2.58f),
                            PathNode.LineTo(17.0f, 17.0f),
                            PathNode.RelativeLineTo(5.0f, -5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(4.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedLogout = built
        return built
    }

private var cachedLogout: ImageVector? = null

val Icons.AutoMirrored.Filled.OpenInNew: ImageVector
    get() {
        val cached = cachedOpenInNew
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Filled.OpenInNew",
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

val Icons.AutoMirrored.Filled.Sort: ImageVector
    get() {
        val cached = cachedSort
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "AutoMirrored.Filled.Sort",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                    autoMirror = true,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(3.0f, 18.0f),
                            PathNode.RelativeHorizontalTo(6.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(3.0f, 16.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.0f, 6.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(18.0f),
                            PathNode.LineTo(21.0f, 6.0f),
                            PathNode.LineTo(3.0f, 6.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.0f, 13.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(3.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSort = built
        return built
    }

private var cachedSort: ImageVector? = null
