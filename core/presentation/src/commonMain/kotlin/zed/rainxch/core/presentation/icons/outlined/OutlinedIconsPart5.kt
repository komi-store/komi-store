@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Outlined.SearchOff: ImageVector
    get() {
        val cached = cachedSearchOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.SearchOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(15.5f, 14.0f),
                            PathNode.RelativeHorizontalTo(-0.79f),
                            PathNode.RelativeLineTo(-0.28f, -0.27f),
                            PathNode.CurveTo(15.41f, 12.59f, 16.0f, 11.11f, 16.0f, 9.5f),
                            PathNode.CurveTo(16.0f, 5.91f, 13.09f, 3.0f, 9.5f, 3.0f),
                            PathNode.CurveTo(6.08f, 3.0f, 3.28f, 5.64f, 3.03f, 9.0f),
                            PathNode.RelativeHorizontalTo(2.02f),
                            PathNode.CurveTo(5.3f, 6.75f, 7.18f, 5.0f, 9.5f, 5.0f),
                            PathNode.CurveTo(11.99f, 5.0f, 14.0f, 7.01f, 14.0f, 9.5f),
                            PathNode.ReflectiveCurveTo(11.99f, 14.0f, 9.5f, 14.0f),
                            PathNode.RelativeCurveTo(-0.17f, 0.0f, -0.33f, -0.03f, -0.5f, -0.05f),
                            PathNode.RelativeVerticalTo(2.02f),
                            PathNode.CurveTo(9.17f, 15.99f, 9.33f, 16.0f, 9.5f, 16.0f),
                            PathNode.RelativeCurveTo(1.61f, 0.0f, 3.09f, -0.59f, 4.23f, -1.57f),
                            PathNode.LineTo(14.0f, 14.71f),
                            PathNode.RelativeVerticalTo(0.79f),
                            PathNode.RelativeLineTo(5.0f, 4.99f),
                            PathNode.LineTo(20.49f, 19.0f),
                            PathNode.LineTo(15.5f, 14.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(6.47f, 10.82f),
                            PathNode.RelativeLineTo(-2.47f, 2.47f),
                            PathNode.RelativeLineTo(-2.47f, -2.47f),
                            PathNode.RelativeLineTo(-0.71f, 0.71f),
                            PathNode.RelativeLineTo(2.47f, 2.47f),
                            PathNode.RelativeLineTo(-2.47f, 2.47f),
                            PathNode.RelativeLineTo(0.71f, 0.71f),
                            PathNode.RelativeLineTo(2.47f, -2.47f),
                            PathNode.RelativeLineTo(2.47f, 2.47f),
                            PathNode.RelativeLineTo(0.71f, -0.71f),
                            PathNode.RelativeLineTo(-2.47f, -2.47f),
                            PathNode.RelativeLineTo(2.47f, -2.47f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSearchOff = built
        return built
    }

private var cachedSearchOff: ImageVector? = null

val Icons.Outlined.SentimentDissatisfied: ImageVector
    get() {
        val cached = cachedSentimentDissatisfied
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.SentimentDissatisfied",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(15.5f, 9.5f),
                            PathNode.RelativeMoveTo(-1.5f, 0.0f),
                            PathNode.RelativeArcTo(1.5f, 1.5f, 0.0f, true, true, 3.0f, 0.0f),
                            PathNode.RelativeArcTo(1.5f, 1.5f, 0.0f, true, true, -3.0f, 0.0f),
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(8.5f, 9.5f),
                            PathNode.RelativeMoveTo(-1.5f, 0.0f),
                            PathNode.RelativeArcTo(1.5f, 1.5f, 0.0f, true, true, 3.0f, 0.0f),
                            PathNode.RelativeArcTo(1.5f, 1.5f, 0.0f, true, true, -3.0f, 0.0f),
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 14.0f),
                            PathNode.RelativeCurveTo(-2.33f, 0.0f, -4.32f, 1.45f, -5.12f, 3.5f),
                            PathNode.RelativeHorizontalTo(1.67f),
                            PathNode.RelativeCurveTo(0.69f, -1.19f, 1.97f, -2.0f, 3.45f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.75f, 0.81f, 3.45f, 2.0f),
                            PathNode.RelativeHorizontalTo(1.67f),
                            PathNode.RelativeCurveTo(-0.8f, -2.05f, -2.79f, -3.5f, -5.12f, -3.5f),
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
        cachedSentimentDissatisfied = built
        return built
    }

private var cachedSentimentDissatisfied: ImageVector? = null

val Icons.Outlined.StarOutline: ImageVector
    get() {
        val cached = cachedStarOutline
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.StarOutline",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(22.0f, 9.24f),
                            PathNode.RelativeLineTo(-7.19f, -0.62f),
                            PathNode.LineTo(12.0f, 2.0f),
                            PathNode.LineTo(9.19f, 8.63f),
                            PathNode.LineTo(2.0f, 9.24f),
                            PathNode.RelativeLineTo(5.46f, 4.73f),
                            PathNode.LineTo(5.82f, 21.0f),
                            PathNode.LineTo(12.0f, 17.27f),
                            PathNode.LineTo(18.18f, 21.0f),
                            PathNode.RelativeLineTo(-1.63f, -7.03f),
                            PathNode.LineTo(22.0f, 9.24f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 15.4f),
                            PathNode.RelativeLineTo(-3.76f, 2.27f),
                            PathNode.RelativeLineTo(1.0f, -4.28f),
                            PathNode.RelativeLineTo(-3.32f, -2.88f),
                            PathNode.RelativeLineTo(4.38f, -0.38f),
                            PathNode.LineTo(12.0f, 6.1f),
                            PathNode.RelativeLineTo(1.71f, 4.04f),
                            PathNode.RelativeLineTo(4.38f, 0.38f),
                            PathNode.RelativeLineTo(-3.32f, 2.88f),
                            PathNode.RelativeLineTo(1.0f, 4.28f),
                            PathNode.LineTo(12.0f, 15.4f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedStarOutline = built
        return built
    }

private var cachedStarOutline: ImageVector? = null

val Icons.Outlined.Translate: ImageVector
    get() {
        val cached = cachedTranslate
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Translate",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.87f, 15.07f),
                            PathNode.RelativeLineTo(-2.54f, -2.51f),
                            PathNode.RelativeLineTo(0.03f, -0.03f),
                            PathNode.RelativeCurveTo(1.74f, -1.94f, 2.98f, -4.17f, 3.71f, -6.53f),
                            PathNode.LineTo(17.0f, 6.0f),
                            PathNode.LineTo(17.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-7.0f),
                            PathNode.LineTo(10.0f, 2.0f),
                            PathNode.LineTo(8.0f, 2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(1.0f, 4.0f),
                            PathNode.RelativeVerticalTo(1.99f),
                            PathNode.RelativeHorizontalTo(11.17f),
                            PathNode.CurveTo(11.5f, 7.92f, 10.44f, 9.75f, 9.0f, 11.35f),
                            PathNode.CurveTo(8.07f, 10.32f, 7.3f, 9.19f, 6.69f, 8.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeCurveTo(0.73f, 1.63f, 1.73f, 3.17f, 2.98f, 4.56f),
                            PathNode.RelativeLineTo(-5.09f, 5.02f),
                            PathNode.LineTo(4.0f, 19.0f),
                            PathNode.RelativeLineTo(5.0f, -5.0f),
                            PathNode.RelativeLineTo(3.11f, 3.11f),
                            PathNode.RelativeLineTo(0.76f, -2.04f),
                            PathNode.Close,
                            PathNode.MoveTo(18.5f, 10.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.LineTo(12.0f, 22.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeLineTo(1.12f, -3.0f),
                            PathNode.RelativeHorizontalTo(4.75f),
                            PathNode.LineTo(21.0f, 22.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeLineTo(-4.5f, -12.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.88f, 17.0f),
                            PathNode.RelativeLineTo(1.62f, -4.33f),
                            PathNode.LineTo(19.12f, 17.0f),
                            PathNode.RelativeHorizontalTo(-3.24f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedTranslate = built
        return built
    }

private var cachedTranslate: ImageVector? = null

val Icons.Outlined.TravelExplore: ImageVector
    get() {
        val cached = cachedTravelExplore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.TravelExplore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.3f, 16.9f),
                            PathNode.RelativeCurveTo(0.4f, -0.7f, 0.7f, -1.5f, 0.7f, -2.4f),
                            PathNode.RelativeCurveTo(0.0f, -2.5f, -2.0f, -4.5f, -4.5f, -4.5f),
                            PathNode.ReflectiveCurveTo(11.0f, 12.0f, 11.0f, 14.5f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, 4.5f, 4.5f, 4.5f),
                            PathNode.RelativeCurveTo(0.9f, 0.0f, 1.7f, -0.3f, 2.4f, -0.7f),
                            PathNode.RelativeLineTo(3.2f, 3.2f),
                            PathNode.RelativeLineTo(1.4f, -1.4f),
                            PathNode.LineTo(19.3f, 16.9f),
                            PathNode.Close,
                            PathNode.MoveTo(15.5f, 17.0f),
                            PathNode.RelativeCurveTo(-1.4f, 0.0f, -2.5f, -1.1f, -2.5f, -2.5f),
                            PathNode.RelativeReflectiveCurveTo(1.1f, -2.5f, 2.5f, -2.5f),
                            PathNode.RelativeReflectiveCurveTo(2.5f, 1.1f, 2.5f, 2.5f),
                            PathNode.ReflectiveCurveTo(16.9f, 17.0f, 15.5f, 17.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 20.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.CurveTo(6.48f, 22.0f, 2.0f, 17.52f, 2.0f, 12.0f),
                            PathNode.CurveTo(2.0f, 6.48f, 6.48f, 2.0f, 12.0f, 2.0f),
                            PathNode.RelativeCurveTo(4.84f, 0.0f, 8.87f, 3.44f, 9.8f, 8.0f),
                            PathNode.RelativeHorizontalTo(-2.07f),
                            PathNode.RelativeCurveTo(-0.64f, -2.46f, -2.4f, -4.47f, -4.73f, -5.41f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, -0.9f, 2.0f, -2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, -0.45f, 1.0f, -1.0f, 1.0f),
                            PathNode.HorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(3.0f),
                            PathNode.HorizontalTo(9.0f),
                            PathNode.RelativeLineTo(-4.79f, -4.79f),
                            PathNode.CurveTo(4.08f, 10.79f, 4.0f, 11.38f, 4.0f, 12.0f),
                            PathNode.CurveTo(4.0f, 16.41f, 7.59f, 20.0f, 12.0f, 20.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedTravelExplore = built
        return built
    }

private var cachedTravelExplore: ImageVector? = null

val Icons.Outlined.Tune: ImageVector
    get() {
        val cached = cachedTune
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Tune",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(3.0f, 17.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(6.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(3.0f, 17.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.0f, 5.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.LineTo(13.0f, 5.0f),
                            PathNode.LineTo(3.0f, 5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 21.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(-8.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 9.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(3.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.LineTo(9.0f, 9.0f),
                            PathNode.LineTo(7.0f, 9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(21.0f, 13.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.LineTo(11.0f, 11.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.LineTo(17.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(21.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(17.0f, 3.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedTune = built
        return built
    }

private var cachedTune: ImageVector? = null
