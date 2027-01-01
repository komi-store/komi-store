@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Outlined.Leaderboard: ImageVector
    get() {
        val cached = cachedLeaderboard
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Leaderboard",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.0f, 11.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.HorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.HorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(12.0f),
                            PathNode.RelativeHorizontalTo(20.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.HorizontalTo(16.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(4.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(8.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                            PathNode.MoveTo(20.0f, 19.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-6.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.VerticalTo(19.0f),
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

val Icons.Outlined.Link: ImageVector
    get() {
        val cached = cachedLink
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Link",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(1.65f, 0.0f, 3.0f, 1.35f, 3.0f, 3.0f),
                            PathNode.RelativeReflectiveCurveTo(-1.35f, 3.0f, -3.0f, 3.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(2.76f, 0.0f, 5.0f, -2.24f, 5.0f, -5.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.24f, -5.0f, -5.0f, -5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 15.0f),
                            PathNode.LineTo(7.0f, 15.0f),
                            PathNode.RelativeCurveTo(-1.65f, 0.0f, -3.0f, -1.35f, -3.0f, -3.0f),
                            PathNode.RelativeReflectiveCurveTo(1.35f, -3.0f, 3.0f, -3.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(11.0f, 7.0f),
                            PathNode.LineTo(7.0f, 7.0f),
                            PathNode.RelativeCurveTo(-2.76f, 0.0f, -5.0f, 2.24f, -5.0f, 5.0f),
                            PathNode.RelativeReflectiveCurveTo(2.24f, 5.0f, 5.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(8.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(8.0f, 13.0f),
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

val Icons.Outlined.OpenInBrowser: ImageVector
    get() {
        val cached = cachedOpenInBrowser
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.OpenInBrowser",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.0f, 4.0f),
                            PathNode.LineTo(5.0f, 4.0f),
                            PathNode.RelativeCurveTo(-1.11f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(12.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.89f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(5.0f, 18.0f),
                            PathNode.LineTo(5.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(21.0f, 6.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.89f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 10.0f),
                            PathNode.RelativeLineTo(-4.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(3.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-6.0f),
                            PathNode.RelativeHorizontalTo(3.0f),
                            PathNode.RelativeLineTo(-4.0f, -4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedOpenInBrowser = built
        return built
    }

private var cachedOpenInBrowser: ImageVector? = null

val Icons.Outlined.Person2: ImageVector
    get() {
        val cached = cachedPerson2
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Person2",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(18.39f, 14.56f),
                            PathNode.CurveTo(16.71f, 13.7f, 14.53f, 13.0f, 12.0f, 13.0f),
                            PathNode.RelativeCurveTo(-2.53f, 0.0f, -4.71f, 0.7f, -6.39f, 1.56f),
                            PathNode.CurveTo(4.61f, 15.07f, 4.0f, 16.1f, 4.0f, 17.22f),
                            PathNode.VerticalTo(20.0f),
                            PathNode.RelativeHorizontalTo(16.0f),
                            PathNode.RelativeVerticalTo(-2.78f),
                            PathNode.CurveTo(20.0f, 16.1f, 19.39f, 15.07f, 18.39f, 14.56f),
                            PathNode.Close,
                            PathNode.MoveTo(18.0f, 18.0f),
                            PathNode.HorizontalTo(6.0f),
                            PathNode.RelativeVerticalTo(-0.78f),
                            PathNode.RelativeCurveTo(0.0f, -0.38f, 0.2f, -0.72f, 0.52f, -0.88f),
                            PathNode.CurveTo(7.71f, 15.73f, 9.63f, 15.0f, 12.0f, 15.0f),
                            PathNode.RelativeCurveTo(2.37f, 0.0f, 4.29f, 0.73f, 5.48f, 1.34f),
                            PathNode.CurveTo(17.8f, 16.5f, 18.0f, 16.84f, 18.0f, 17.22f),
                            PathNode.VerticalTo(18.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(9.78f, 12.0f),
                            PathNode.RelativeHorizontalTo(4.44f),
                            PathNode.RelativeCurveTo(1.21f, 0.0f, 2.14f, -1.06f, 1.98f, -2.26f),
                            PathNode.RelativeLineTo(-0.32f, -2.45f),
                            PathNode.CurveTo(15.57f, 5.39f, 13.92f, 4.0f, 12.0f, 4.0f),
                            PathNode.ReflectiveCurveTo(8.43f, 5.39f, 8.12f, 7.29f),
                            PathNode.LineTo(7.8f, 9.74f),
                            PathNode.CurveTo(7.64f, 10.94f, 8.57f, 12.0f, 9.78f, 12.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.1f, 7.59f),
                            PathNode.CurveTo(10.26f, 6.67f, 11.06f, 6.0f, 12.0f, 6.0f),
                            PathNode.RelativeReflectiveCurveTo(1.74f, 0.67f, 1.9f, 1.59f),
                            PathNode.LineTo(14.22f, 10.0f),
                            PathNode.HorizontalTo(9.78f),
                            PathNode.LineTo(10.1f, 7.59f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedPerson2 = built
        return built
    }

private var cachedPerson2: ImageVector? = null

val Icons.Outlined.PhoneAndroid: ImageVector
    get() {
        val cached = cachedPhoneAndroid
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.PhoneAndroid",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.0f, 1.0f),
                            PathNode.LineTo(8.0f, 1.0f),
                            PathNode.CurveTo(6.34f, 1.0f, 5.0f, 2.34f, 5.0f, 4.0f),
                            PathNode.RelativeVerticalTo(16.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.66f, 1.34f, 3.0f, 3.0f, 3.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeCurveTo(1.66f, 0.0f, 3.0f, -1.34f, 3.0f, -3.0f),
                            PathNode.LineTo(19.0f, 4.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.66f, -1.34f, -3.0f, -3.0f, -3.0f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 18.0f),
                            PathNode.LineTo(7.0f, 18.0f),
                            PathNode.LineTo(7.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 21.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-1.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(1.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedPhoneAndroid = built
        return built
    }

private var cachedPhoneAndroid: ImageVector? = null

val Icons.Outlined.RemoveCircleOutline: ImageVector
    get() {
        val cached = cachedRemoveCircleOutline
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.RemoveCircleOutline",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(7.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(7.0f, 11.0f),
                            PathNode.Close,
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
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedRemoveCircleOutline = built
        return built
    }

private var cachedRemoveCircleOutline: ImageVector? = null

val Icons.Outlined.Schedule: ImageVector
    get() {
        val cached = cachedSchedule
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Schedule",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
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
                            PathNode.MoveTo(12.5f, 7.0f),
                            PathNode.LineTo(11.0f, 7.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeLineTo(5.25f, 3.15f),
                            PathNode.RelativeLineTo(0.75f, -1.23f),
                            PathNode.RelativeLineTo(-4.5f, -2.67f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSchedule = built
        return built
    }

private var cachedSchedule: ImageVector? = null
