@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.Restore: ImageVector
    get() {
        val cached = cachedRestore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Restore",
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
        cachedRestore = built
        return built
    }

private var cachedRestore: ImageVector? = null

val Icons.Filled.Schedule: ImageVector
    get() {
        val cached = cachedSchedule
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Schedule",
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
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.5f, 7.0f),
                            PathNode.HorizontalTo(11.0f),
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

val Icons.Filled.Science: ImageVector
    get() {
        val cached = cachedScience
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Science",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(19.8f, 18.4f),
                            PathNode.LineTo(14.0f, 10.67f),
                            PathNode.VerticalTo(6.5f),
                            PathNode.RelativeLineTo(1.35f, -1.69f),
                            PathNode.CurveTo(15.61f, 4.48f, 15.38f, 4.0f, 14.96f, 4.0f),
                            PathNode.HorizontalTo(9.04f),
                            PathNode.CurveTo(8.62f, 4.0f, 8.39f, 4.48f, 8.65f, 4.81f),
                            PathNode.LineTo(10.0f, 6.5f),
                            PathNode.RelativeVerticalTo(4.17f),
                            PathNode.LineTo(4.2f, 18.4f),
                            PathNode.CurveTo(3.71f, 19.06f, 4.18f, 20.0f, 5.0f, 20.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.CurveTo(19.82f, 20.0f, 20.29f, 19.06f, 19.8f, 18.4f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedScience = built
        return built
    }

private var cachedScience: ImageVector? = null

val Icons.Filled.Security: ImageVector
    get() {
        val cached = cachedSecurity
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Security",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 1.0f),
                            PathNode.LineTo(3.0f, 5.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeCurveTo(0.0f, 5.55f, 3.84f, 10.74f, 9.0f, 12.0f),
                            PathNode.RelativeCurveTo(5.16f, -1.26f, 9.0f, -6.45f, 9.0f, -12.0f),
                            PathNode.LineTo(21.0f, 5.0f),
                            PathNode.RelativeLineTo(-9.0f, -4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 11.99f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.RelativeCurveTo(-0.53f, 4.12f, -3.28f, 7.79f, -7.0f, 8.94f),
                            PathNode.LineTo(12.0f, 12.0f),
                            PathNode.LineTo(5.0f, 12.0f),
                            PathNode.LineTo(5.0f, 6.3f),
                            PathNode.RelativeLineTo(7.0f, -3.11f),
                            PathNode.RelativeVerticalTo(8.8f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSecurity = built
        return built
    }

private var cachedSecurity: ImageVector? = null

val Icons.Filled.Smartphone: ImageVector
    get() {
        val cached = cachedSmartphone
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Smartphone",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 1.01f),
                            PathNode.LineTo(7.0f, 1.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(18.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.VerticalTo(3.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -1.99f, -2.0f, -1.99f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 19.0f),
                            PathNode.HorizontalTo(7.0f),
                            PathNode.VerticalTo(5.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSmartphone = built
        return built
    }

private var cachedSmartphone: ImageVector? = null

val Icons.Filled.Speed: ImageVector
    get() {
        val cached = cachedSpeed
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Speed",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.38f, 8.57f),
                            PathNode.RelativeLineTo(-1.23f, 1.85f),
                            PathNode.RelativeArcTo(8.0f, 8.0f, 0.0f, false, true, -0.22f, 7.58f),
                            PathNode.LineTo(5.07f, 18.0f),
                            PathNode.ArcTo(8.0f, 8.0f, 0.0f, false, true, 15.58f, 6.85f),
                            PathNode.RelativeLineTo(1.85f, -1.23f),
                            PathNode.ArcTo(10.0f, 10.0f, 0.0f, false, false, 3.35f, 19.0f),
                            PathNode.RelativeArcTo(2.0f, 2.0f, 0.0f, false, false, 1.72f, 1.0f),
                            PathNode.RelativeHorizontalTo(13.85f),
                            PathNode.RelativeArcTo(2.0f, 2.0f, 0.0f, false, false, 1.74f, -1.0f),
                            PathNode.RelativeArcTo(10.0f, 10.0f, 0.0f, false, false, -0.27f, -10.44f),
                            PathNode.Close,
                            PathNode.MoveTo(10.59f, 15.41f),
                            PathNode.RelativeArcTo(2.0f, 2.0f, 0.0f, false, false, 2.83f, 0.0f),
                            PathNode.RelativeLineTo(5.66f, -8.49f),
                            PathNode.RelativeLineTo(-8.49f, 5.66f),
                            PathNode.RelativeArcTo(2.0f, 2.0f, 0.0f, false, false, 0.0f, 2.83f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedSpeed = built
        return built
    }

private var cachedSpeed: ImageVector? = null

val Icons.Filled.Tag: ImageVector
    get() {
        val cached = cachedTag
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Tag",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.0f, 10.0f),
                            PathNode.LineTo(20.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(16.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.LineTo(10.0f, 4.0f),
                            PathNode.LineTo(8.0f, 4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.LineTo(4.0f, 8.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.LineTo(4.0f, 14.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 14.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedTag = built
        return built
    }

private var cachedTag: ImageVector? = null

val Icons.Filled.Tune: ImageVector
    get() {
        val cached = cachedTune
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Tune",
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
