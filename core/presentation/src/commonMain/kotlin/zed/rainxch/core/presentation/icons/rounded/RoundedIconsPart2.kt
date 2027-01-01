@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.rounded

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Rounded.FilterList: ImageVector
    get() {
        val cached = cachedFilterList
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.FilterList",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(11.0f, 18.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.0f, 7.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(16.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.LineTo(4.0f, 6.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 13.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.LineTo(7.0f, 11.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFilterList = built
        return built
    }

private var cachedFilterList: ImageVector? = null

val Icons.Rounded.InstallMobile: ImageVector
    get() {
        val cached = cachedInstallMobile
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.InstallMobile",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(18.71f, 13.29f),
                            PathNode.RelativeLineTo(3.59f, -3.59f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.RelativeLineTo(0.0f, 0.0f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.LineTo(19.0f, 10.17f),
                            PathNode.VerticalTo(4.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(0.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeVerticalTo(6.17f),
                            PathNode.RelativeLineTo(-1.89f, -1.88f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.RelativeLineTo(0.0f, 0.0f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f),
                            PathNode.RelativeLineTo(3.59f, 3.59f),
                            PathNode.CurveTo(17.69f, 13.68f, 18.32f, 13.68f, 18.71f, 13.29f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.0f, 18.0f),
                            PathNode.HorizontalTo(7.0f),
                            PathNode.VerticalTo(6.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.VerticalTo(1.0f),
                            PathNode.HorizontalTo(7.0f),
                            PathNode.CurveTo(5.9f, 1.0f, 5.0f, 1.9f, 5.0f, 3.0f),
                            PathNode.RelativeVerticalTo(18.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(10.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.RelativeVerticalTo(-5.0f),
                            PathNode.RelativeHorizontalTo(-2.0f),
                            PathNode.VerticalTo(18.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedInstallMobile = built
        return built
    }

private var cachedInstallMobile: ImageVector? = null

val Icons.Rounded.LinkOff: ImageVector
    get() {
        val cached = cachedLinkOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.LinkOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(14.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(2.87f),
                            PathNode.RelativeCurveTo(1.46f, 0.0f, 2.8f, 0.98f, 3.08f, 2.42f),
                            PathNode.RelativeCurveTo(0.31f, 1.64f, -0.74f, 3.11f, -2.22f, 3.48f),
                            PathNode.RelativeLineTo(1.53f, 1.53f),
                            PathNode.RelativeCurveTo(1.77f, -0.91f, 2.95f, -2.82f, 2.7f, -5.01f),
                            PathNode.CurveTo(21.68f, 8.86f, 19.37f, 7.0f, 16.79f, 7.0f),
                            PathNode.HorizontalTo(14.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.CurveTo(13.0f, 8.55f, 13.45f, 9.0f, 14.0f, 9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(3.51f, 3.51f),
                            PathNode.RelativeCurveTo(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0.0f),
                            PathNode.RelativeCurveTo(-0.39f, 0.39f, -0.39f, 1.02f, 0.0f, 1.41f),
                            PathNode.RelativeLineTo(2.64f, 2.64f),
                            PathNode.RelativeCurveTo(-1.77f, 0.91f, -2.95f, 2.82f, -2.7f, 5.01f),
                            PathNode.CurveTo(2.32f, 15.14f, 4.63f, 17.0f, 7.21f, 17.0f),
                            PathNode.HorizontalTo(10.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.HorizontalTo(7.13f),
                            PathNode.RelativeCurveTo(-1.46f, 0.0f, -2.8f, -0.98f, -3.08f, -2.42f),
                            PathNode.CurveTo(3.74f, 10.94f, 4.8f, 9.47f, 6.27f, 9.1f),
                            PathNode.RelativeLineTo(2.12f, 2.12f),
                            PathNode.CurveTo(8.16f, 11.41f, 8.0f, 11.68f, 8.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(1.17f),
                            PathNode.RelativeLineTo(8.9f, 8.9f),
                            PathNode.RelativeCurveTo(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0.0f),
                            PathNode.RelativeCurveTo(0.39f, -0.39f, 0.39f, -1.02f, 0.0f, -1.41f),
                            PathNode.LineTo(3.51f, 3.51f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 11.0f),
                            PathNode.RelativeLineTo(1.71f, 1.71f),
                            PathNode.CurveTo(15.89f, 12.53f, 16.0f, 12.28f, 16.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.HorizontalTo(14.0f),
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

val Icons.Rounded.OpenInBrowser: ImageVector
    get() {
        val cached = cachedOpenInBrowser
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.OpenInBrowser",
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
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(3.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.LineTo(5.0f, 18.0f),
                            PathNode.LineTo(5.0f, 8.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeHorizontalTo(-3.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(3.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(21.0f, 6.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.89f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(11.65f, 10.35f),
                            PathNode.RelativeLineTo(-2.79f, 2.79f),
                            PathNode.RelativeCurveTo(-0.32f, 0.32f, -0.1f, 0.86f, 0.35f, 0.86f),
                            PathNode.LineTo(11.0f, 14.0f),
                            PathNode.RelativeVerticalTo(5.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-5.0f),
                            PathNode.RelativeHorizontalTo(1.79f),
                            PathNode.RelativeCurveTo(0.45f, 0.0f, 0.67f, -0.54f, 0.35f, -0.85f),
                            PathNode.RelativeLineTo(-2.79f, -2.79f),
                            PathNode.RelativeCurveTo(-0.19f, -0.2f, -0.51f, -0.2f, -0.7f, -0.01f),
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

val Icons.Rounded.Pause: ImageVector
    get() {
        val cached = cachedPause
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.Pause",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(8.0f, 19.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(10.0f, 7.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.0f, 7.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(18.0f, 7.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.0f, 0.9f, -2.0f, 2.0f),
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

val Icons.Rounded.PersonAdd: ImageVector
    get() {
        val cached = cachedPersonAdd
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.PersonAdd",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(15.0f, 12.0f),
                            PathNode.RelativeCurveTo(2.21f, 0.0f, 4.0f, -1.79f, 4.0f, -4.0f),
                            PathNode.RelativeReflectiveCurveTo(-1.79f, -4.0f, -4.0f, -4.0f),
                            PathNode.RelativeReflectiveCurveTo(-4.0f, 1.79f, -4.0f, 4.0f),
                            PathNode.RelativeReflectiveCurveTo(1.79f, 4.0f, 4.0f, 4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(6.0f, 10.0f),
                            PathNode.LineTo(6.0f, 8.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.55f, -0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.LineTo(2.0f, 10.0f),
                            PathNode.RelativeCurveTo(-0.55f, 0.0f, -1.0f, 0.45f, -1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, -1.0f, -1.0f, -1.0f),
                            PathNode.LineTo(6.0f, 10.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.0f, 14.0f),
                            PathNode.RelativeCurveTo(-2.67f, 0.0f, -8.0f, 1.34f, -8.0f, 4.0f),
                            PathNode.RelativeVerticalTo(1.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-1.0f),
                            PathNode.RelativeCurveTo(0.0f, -2.66f, -5.33f, -4.0f, -8.0f, -4.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedPersonAdd = built
        return built
    }

private var cachedPersonAdd: ImageVector? = null

val Icons.Rounded.RateReview: ImageVector
    get() {
        val cached = cachedRateReview
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Rounded.RateReview",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.0f, 2.0f),
                            PathNode.LineTo(4.0f, 2.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(18.0f),
                            PathNode.RelativeLineTo(4.0f, -4.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.LineTo(22.0f, 4.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(6.0f, 14.0f),
                            PathNode.RelativeVerticalTo(-2.47f),
                            PathNode.RelativeLineTo(6.88f, -6.88f),
                            PathNode.RelativeCurveTo(0.2f, -0.2f, 0.51f, -0.2f, 0.71f, 0.0f),
                            PathNode.RelativeLineTo(1.77f, 1.77f),
                            PathNode.RelativeCurveTo(0.2f, 0.2f, 0.2f, 0.51f, 0.0f, 0.71f),
                            PathNode.LineTo(8.47f, 14.0f),
                            PathNode.LineTo(6.0f, 14.0f),
                            PathNode.Close,
                            PathNode.MoveTo(17.0f, 14.0f),
                            PathNode.RelativeHorizontalTo(-6.5f),
                            PathNode.RelativeLineTo(2.0f, -2.0f),
                            PathNode.LineTo(17.0f, 12.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, 0.45f, 1.0f, 1.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.45f, 1.0f, -1.0f, 1.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedRateReview = built
        return built
    }

private var cachedRateReview: ImageVector? = null
