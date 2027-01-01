@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.MoreHoriz: ImageVector
    get() {
        val cached = cachedMoreHoriz
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.MoreHoriz",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(6.0f, 10.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(18.0f, 10.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 10.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedMoreHoriz = built
        return built
    }

private var cachedMoreHoriz: ImageVector? = null

val Icons.Filled.NewReleases: ImageVector
    get() {
        val cached = cachedNewReleases
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.NewReleases",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(23.0f, 12.0f),
                            PathNode.RelativeLineTo(-2.44f, -2.78f),
                            PathNode.RelativeLineTo(0.34f, -3.68f),
                            PathNode.RelativeLineTo(-3.61f, -0.82f),
                            PathNode.RelativeLineTo(-1.89f, -3.18f),
                            PathNode.LineTo(12.0f, 3.0f),
                            PathNode.LineTo(8.6f, 1.54f),
                            PathNode.LineTo(6.71f, 4.72f),
                            PathNode.RelativeLineTo(-3.61f, 0.81f),
                            PathNode.RelativeLineTo(0.34f, 3.68f),
                            PathNode.LineTo(1.0f, 12.0f),
                            PathNode.RelativeLineTo(2.44f, 2.78f),
                            PathNode.RelativeLineTo(-0.34f, 3.69f),
                            PathNode.RelativeLineTo(3.61f, 0.82f),
                            PathNode.RelativeLineTo(1.89f, 3.18f),
                            PathNode.LineTo(12.0f, 21.0f),
                            PathNode.RelativeLineTo(3.4f, 1.46f),
                            PathNode.RelativeLineTo(1.89f, -3.18f),
                            PathNode.RelativeLineTo(3.61f, -0.82f),
                            PathNode.RelativeLineTo(-0.34f, -3.68f),
                            PathNode.LineTo(23.0f, 12.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 17.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(13.0f, 13.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.LineTo(11.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedNewReleases = built
        return built
    }

private var cachedNewReleases: ImageVector? = null

val Icons.Filled.OpenInBrowser: ImageVector
    get() {
        val cached = cachedOpenInBrowser
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.OpenInBrowser",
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

val Icons.Filled.Pause: ImageVector
    get() {
        val cached = cachedPause
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Pause",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(6.0f, 19.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(10.0f, 5.0f),
                            PathNode.LineTo(6.0f, 5.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 5.0f),
                            PathNode.RelativeVerticalTo(14.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.LineTo(18.0f, 5.0f),
                            PathNode.RelativeHorizontalTo(-4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedPause = built
        return built
    }

private var cachedPause: ImageVector? = null

val Icons.Filled.Person2: ImageVector
    get() {
        val cached = cachedPerson2
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Person2",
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

val Icons.Filled.PrivacyTip: ImageVector
    get() {
        val cached = cachedPrivacyTip
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.PrivacyTip",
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
                            PathNode.VerticalTo(5.0f),
                            PathNode.LineTo(12.0f, 1.0f),
                            PathNode.LineTo(12.0f, 1.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 7.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.VerticalTo(7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.0f, 11.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.VerticalTo(11.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedPrivacyTip = built
        return built
    }

private var cachedPrivacyTip: ImageVector? = null

val Icons.Filled.RadioButtonChecked: ImageVector
    get() {
        val cached = cachedRadioButtonChecked
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.RadioButtonChecked",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 7.0f),
                            PathNode.RelativeCurveTo(-2.76f, 0.0f, -5.0f, 2.24f, -5.0f, 5.0f),
                            PathNode.RelativeReflectiveCurveTo(2.24f, 5.0f, 5.0f, 5.0f),
                            PathNode.RelativeReflectiveCurveTo(5.0f, -2.24f, 5.0f, -5.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.24f, -5.0f, -5.0f, -5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.CurveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f),
                            PathNode.RelativeReflectiveCurveTo(4.48f, 10.0f, 10.0f, 10.0f),
                            PathNode.RelativeReflectiveCurveTo(10.0f, -4.48f, 10.0f, -10.0f),
                            PathNode.ReflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f),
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
        cachedRadioButtonChecked = built
        return built
    }

private var cachedRadioButtonChecked: ImageVector? = null

val Icons.Filled.RadioButtonUnchecked: ImageVector
    get() {
        val cached = cachedRadioButtonUnchecked
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.RadioButtonUnchecked",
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
        cachedRadioButtonUnchecked = built
        return built
    }

private var cachedRadioButtonUnchecked: ImageVector? = null
