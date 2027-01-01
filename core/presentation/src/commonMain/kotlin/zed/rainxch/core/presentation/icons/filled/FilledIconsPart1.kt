@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.Apartment: ImageVector
    get() {
        val cached = cachedApartment
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Apartment",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 11.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.HorizontalTo(7.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.HorizontalTo(3.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.HorizontalTo(17.0f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 19.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(19.0f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 15.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(15.0f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 11.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.VerticalTo(9.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 15.0f),
                            PathNode.HorizontalTo(9.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(15.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 11.0f),
                            PathNode.HorizontalTo(9.0f),
                            PathNode.VerticalTo(9.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 7.0f),
                            PathNode.HorizontalTo(9.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.0f, 15.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(15.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.VerticalTo(9.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(19.0f, 19.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(19.0f),
                            PathNode.Close,
                            PathNode.MoveTo(19.0f, 15.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.VerticalTo(15.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedApartment = built
        return built
    }

private var cachedApartment: ImageVector? = null

val Icons.Filled.Apps: ImageVector
    get() {
        val cached = cachedApps
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Apps",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(8.0f, 4.0f),
                            PathNode.LineTo(4.0f, 4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(4.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.LineTo(4.0f, 16.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(4.0f, 14.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.LineTo(4.0f, 10.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 14.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(16.0f, 4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(20.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(14.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(16.0f, 14.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(16.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedApps = built
        return built
    }

private var cachedApps: ImageVector? = null

val Icons.Filled.AutoAwesome: ImageVector
    get() {
        val cached = cachedAutoAwesome
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.AutoAwesome",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.0f, 9.0f),
                            PathNode.RelativeLineTo(1.25f, -2.75f),
                            PathNode.LineTo(23.0f, 5.0f),
                            PathNode.RelativeLineTo(-2.75f, -1.25f),
                            PathNode.LineTo(19.0f, 1.0f),
                            PathNode.RelativeLineTo(-1.25f, 2.75f),
                            PathNode.LineTo(15.0f, 5.0f),
                            PathNode.RelativeLineTo(2.75f, 1.25f),
                            PathNode.LineTo(19.0f, 9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.5f, 9.5f),
                            PathNode.LineTo(9.0f, 4.0f),
                            PathNode.LineTo(6.5f, 9.5f),
                            PathNode.LineTo(1.0f, 12.0f),
                            PathNode.RelativeLineTo(5.5f, 2.5f),
                            PathNode.LineTo(9.0f, 20.0f),
                            PathNode.RelativeLineTo(2.5f, -5.5f),
                            PathNode.LineTo(17.0f, 12.0f),
                            PathNode.RelativeLineTo(-5.5f, -2.5f),
                            PathNode.Close,
                            PathNode.MoveTo(19.0f, 15.0f),
                            PathNode.RelativeLineTo(-1.25f, 2.75f),
                            PathNode.LineTo(15.0f, 19.0f),
                            PathNode.RelativeLineTo(2.75f, 1.25f),
                            PathNode.LineTo(19.0f, 23.0f),
                            PathNode.RelativeLineTo(1.25f, -2.75f),
                            PathNode.LineTo(23.0f, 19.0f),
                            PathNode.RelativeLineTo(-2.75f, -1.25f),
                            PathNode.LineTo(19.0f, 15.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedAutoAwesome = built
        return built
    }

private var cachedAutoAwesome: ImageVector? = null

val Icons.Filled.Bookmark: ImageVector
    get() {
        val cached = cachedBookmark
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Bookmark",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 3.0f),
                            PathNode.HorizontalTo(7.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -1.99f, 0.9f, -1.99f, 2.0f),
                            PathNode.LineTo(5.0f, 21.0f),
                            PathNode.RelativeLineTo(7.0f, -3.0f),
                            PathNode.RelativeLineTo(7.0f, 3.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedBookmark = built
        return built
    }

private var cachedBookmark: ImageVector? = null

val Icons.Filled.BugReport: ImageVector
    get() {
        val cached = cachedBugReport
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.BugReport",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(-2.81f),
                            PathNode.RelativeCurveTo(-0.45f, -0.78f, -1.07f, -1.45f, -1.82f, -1.96f),
                            PathNode.LineTo(17.0f, 4.41f),
                            PathNode.LineTo(15.59f, 3.0f),
                            PathNode.RelativeLineTo(-2.17f, 2.17f),
                            PathNode.CurveTo(12.96f, 5.06f, 12.49f, 5.0f, 12.0f, 5.0f),
                            PathNode.RelativeCurveTo(-0.49f, 0.0f, -0.96f, 0.06f, -1.41f, 0.17f),
                            PathNode.LineTo(8.41f, 3.0f),
                            PathNode.LineTo(7.0f, 4.41f),
                            PathNode.RelativeLineTo(1.62f, 1.63f),
                            PathNode.CurveTo(7.88f, 6.55f, 7.26f, 7.22f, 6.81f, 8.0f),
                            PathNode.LineTo(4.0f, 8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.09f),
                            PathNode.RelativeCurveTo(-0.05f, 0.33f, -0.09f, 0.66f, -0.09f, 1.0f),
                            PathNode.RelativeVerticalTo(1.0f),
                            PathNode.LineTo(4.0f, 12.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(1.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.34f, 0.04f, 0.67f, 0.09f, 1.0f),
                            PathNode.LineTo(4.0f, 16.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.81f),
                            PathNode.RelativeCurveTo(1.04f, 1.79f, 2.97f, 3.0f, 5.19f, 3.0f),
                            PathNode.RelativeReflectiveCurveTo(4.15f, -1.21f, 5.19f, -3.0f),
                            PathNode.LineTo(20.0f, 18.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(-2.09f),
                            PathNode.RelativeCurveTo(0.05f, -0.33f, 0.09f, -0.66f, 0.09f, -1.0f),
                            PathNode.RelativeVerticalTo(-1.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-1.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.34f, -0.04f, -0.67f, -0.09f, -1.0f),
                            PathNode.LineTo(20.0f, 10.0f),
                            PathNode.LineTo(20.0f, 8.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 16.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 12.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedBugReport = built
        return built
    }

private var cachedBugReport: ImageVector? = null
