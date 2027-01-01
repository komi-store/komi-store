@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.FolderOff: ImageVector
    get() {
        val cached = cachedFolderOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.FolderOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.0f, 6.0f),
                            PathNode.RelativeHorizontalTo(-8.0f),
                            PathNode.RelativeLineTo(-2.0f, -2.0f),
                            PathNode.HorizontalTo(6.83f),
                            PathNode.RelativeLineTo(14.93f, 14.93f),
                            PathNode.CurveTo(21.91f, 18.65f, 22.0f, 18.34f, 22.0f, 18.0f),
                            PathNode.VerticalTo(8.0f),
                            PathNode.CurveTo(22.0f, 6.9f, 21.1f, 6.0f, 20.0f, 6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(2.1f, 2.1f),
                            PathNode.LineTo(0.69f, 3.51f),
                            PathNode.RelativeLineTo(1.56f, 1.56f),
                            PathNode.CurveTo(2.1f, 5.35f, 2.01f, 5.66f, 2.01f, 6.0f),
                            PathNode.LineTo(2.0f, 18.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(13.17f),
                            PathNode.RelativeLineTo(3.31f, 3.31f),
                            PathNode.RelativeLineTo(1.41f, -1.41f),
                            PathNode.LineTo(2.1f, 2.1f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFolderOff = built
        return built
    }

private var cachedFolderOff: ImageVector? = null

val Icons.Filled.GridView: ImageVector
    get() {
        val cached = cachedGridView
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.GridView",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(3.0f, 3.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.LineTo(11.0f, 3.0f),
                            PathNode.LineTo(3.0f, 3.0f),
                            PathNode.Close,
                            PathNode.MoveTo(9.0f, 9.0f),
                            PathNode.LineTo(5.0f, 9.0f),
                            PathNode.LineTo(5.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.0f, 13.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-8.0f),
                            PathNode.LineTo(3.0f, 13.0f),
                            PathNode.Close,
                            PathNode.MoveTo(9.0f, 19.0f),
                            PathNode.LineTo(5.0f, 19.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 3.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.LineTo(21.0f, 3.0f),
                            PathNode.RelativeHorizontalTo(-8.0f),
                            PathNode.Close,
                            PathNode.MoveTo(19.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(15.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 13.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-8.0f),
                            PathNode.RelativeHorizontalTo(-8.0f),
                            PathNode.Close,
                            PathNode.MoveTo(19.0f, 19.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                        ),
                    pathFillType = PathFillType.EvenOdd,
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedGridView = built
        return built
    }

private var cachedGridView: ImageVector? = null

val Icons.Filled.History: ImageVector
    get() {
        val cached = cachedHistory
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.History",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.0f, 3.0f),
                            PathNode.RelativeCurveTo(-4.97f, 0.0f, -9.0f, 4.03f, -9.0f, 9.0f),
                            PathNode.LineTo(1.0f, 12.0f),
                            PathNode.RelativeLineTo(3.89f, 3.89f),
                            PathNode.RelativeLineTo(0.07f, 0.14f),
                            PathNode.LineTo(9.0f, 12.0f),
                            PathNode.LineTo(6.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, -3.87f, 3.13f, -7.0f, 7.0f, -7.0f),
                            PathNode.RelativeReflectiveCurveTo(7.0f, 3.13f, 7.0f, 7.0f),
                            PathNode.RelativeReflectiveCurveTo(-3.13f, 7.0f, -7.0f, 7.0f),
                            PathNode.RelativeCurveTo(-1.93f, 0.0f, -3.68f, -0.79f, -4.94f, -2.06f),
                            PathNode.RelativeLineTo(-1.42f, 1.42f),
                            PathNode.CurveTo(8.27f, 19.99f, 10.51f, 21.0f, 13.0f, 21.0f),
                            PathNode.RelativeCurveTo(4.97f, 0.0f, 9.0f, -4.03f, 9.0f, -9.0f),
                            PathNode.RelativeReflectiveCurveTo(-4.03f, -9.0f, -9.0f, -9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 8.0f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.RelativeLineTo(4.28f, 2.54f),
                            PathNode.RelativeLineTo(0.72f, -1.21f),
                            PathNode.RelativeLineTo(-3.5f, -2.08f),
                            PathNode.LineTo(13.5f, 8.0f),
                            PathNode.LineTo(12.0f, 8.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedHistory = built
        return built
    }

private var cachedHistory: ImageVector? = null

val Icons.Filled.Leaderboard: ImageVector
    get() {
        val cached = cachedLeaderboard
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Leaderboard",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(7.5f, 21.0f),
                            PathNode.HorizontalTo(2.0f),
                            PathNode.VerticalTo(9.0f),
                            PathNode.RelativeHorizontalTo(5.5f),
                            PathNode.VerticalTo(21.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.75f, 3.0f),
                            PathNode.RelativeHorizontalTo(-5.5f),
                            PathNode.RelativeVerticalTo(18.0f),
                            PathNode.RelativeHorizontalTo(5.5f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.Close,
                            PathNode.MoveTo(22.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(-5.5f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.HorizontalTo(22.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedLeaderboard = built
        return built
    }

private var cachedLeaderboard: ImageVector? = null

val Icons.Filled.Link: ImageVector
    get() {
        val cached = cachedLink
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Link",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(3.9f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.71f, 1.39f, -3.1f, 3.1f, -3.1f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(11.0f, 7.0f),
                            PathNode.LineTo(7.0f, 7.0f),
                            PathNode.RelativeCurveTo(-2.76f, 0.0f, -5.0f, 2.24f, -5.0f, 5.0f),
                            PathNode.RelativeReflectiveCurveTo(2.24f, 5.0f, 5.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-1.9f),
                            PathNode.LineTo(7.0f, 15.1f),
                            PathNode.RelativeCurveTo(-1.71f, 0.0f, -3.1f, -1.39f, -3.1f, -3.1f),
                            PathNode.Close,
                            PathNode.MoveTo(8.0f, 13.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(8.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(1.9f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(1.71f, 0.0f, 3.1f, 1.39f, 3.1f, 3.1f),
                            PathNode.RelativeReflectiveCurveTo(-1.39f, 3.1f, -3.1f, 3.1f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(13.0f, 17.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(2.76f, 0.0f, 5.0f, -2.24f, 5.0f, -5.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.24f, -5.0f, -5.0f, -5.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedLink = built
        return built
    }

private var cachedLink: ImageVector? = null

val Icons.Filled.LinkOff: ImageVector
    get() {
        val cached = cachedLinkOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.LinkOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(1.9f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(1.71f, 0.0f, 3.1f, 1.39f, 3.1f, 3.1f),
                            PathNode.RelativeCurveTo(0.0f, 1.43f, -0.98f, 2.63f, -2.31f, 2.98f),
                            PathNode.RelativeLineTo(1.46f, 1.46f),
                            PathNode.CurveTo(20.88f, 15.61f, 22.0f, 13.95f, 22.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, -2.76f, -2.24f, -5.0f, -5.0f, -5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(16.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(-2.19f),
                            PathNode.RelativeLineTo(2.0f, 2.0f),
                            PathNode.LineTo(16.0f, 13.0f),
                            PathNode.Close,
                            PathNode.MoveTo(2.0f, 4.27f),
                            PathNode.RelativeLineTo(3.11f, 3.11f),
                            PathNode.CurveTo(3.29f, 8.12f, 2.0f, 9.91f, 2.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, 2.76f, 2.24f, 5.0f, 5.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-1.9f),
                            PathNode.LineTo(7.0f, 15.1f),
                            PathNode.RelativeCurveTo(-1.71f, 0.0f, -3.1f, -1.39f, -3.1f, -3.1f),
                            PathNode.RelativeCurveTo(0.0f, -1.59f, 1.21f, -2.9f, 2.76f, -3.07f),
                            PathNode.LineTo(8.73f, 11.0f),
                            PathNode.LineTo(8.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.73f),
                            PathNode.LineTo(13.0f, 15.27f),
                            PathNode.LineTo(13.0f, 17.0f),
                            PathNode.RelativeHorizontalTo(1.73f),
                            PathNode.RelativeLineTo(4.01f, 4.0f),
                            PathNode.LineTo(20.0f, 19.74f),
                            PathNode.LineTo(3.27f, 3.0f),
                            PathNode.LineTo(2.0f, 4.27f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedLinkOff = built
        return built
    }

private var cachedLinkOff: ImageVector? = null

val Icons.Filled.LockOpen: ImageVector
    get() {
        val cached = cachedLockOpen
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.LockOpen",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 17.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(18.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(-1.0f),
                            PathNode.LineTo(17.0f, 6.0f),
                            PathNode.RelativeCurveTo(0.0f, -2.76f, -2.24f, -5.0f, -5.0f, -5.0f),
                            PathNode.ReflectiveCurveTo(7.0f, 3.24f, 7.0f, 6.0f),
                            PathNode.RelativeHorizontalTo(1.9f),
                            PathNode.RelativeCurveTo(0.0f, -1.71f, 1.39f, -3.1f, 3.1f, -3.1f),
                            PathNode.RelativeCurveTo(1.71f, 0.0f, 3.1f, 1.39f, 3.1f, 3.1f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(6.0f, 8.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(20.0f, 10.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(18.0f, 20.0f),
                            PathNode.LineTo(6.0f, 20.0f),
                            PathNode.LineTo(6.0f, 10.0f),
                            PathNode.RelativeHorizontalTo(12.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedLockOpen = built
        return built
    }

private var cachedLockOpen: ImageVector? = null
