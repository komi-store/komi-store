@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.outlined

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Outlined.Apps: ImageVector
    get() {
        val cached = cachedApps
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Apps",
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

val Icons.Outlined.Campaign: ImageVector
    get() {
        val cached = cachedCampaign
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Campaign",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(18.0f, 11.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.67f, 0.0f, 1.33f, 0.0f, 2.0f),
                            PathNode.RelativeCurveTo(1.2f, 0.0f, 2.76f, 0.0f, 4.0f, 0.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.67f, 0.0f, -1.33f, 0.0f, -2.0f),
                            PathNode.CurveTo(20.76f, 11.0f, 19.2f, 11.0f, 18.0f, 11.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.0f, 17.61f),
                            PathNode.RelativeCurveTo(0.96f, 0.71f, 2.21f, 1.65f, 3.2f, 2.39f),
                            PathNode.RelativeCurveTo(0.4f, -0.53f, 0.8f, -1.07f, 1.2f, -1.6f),
                            PathNode.RelativeCurveTo(-0.99f, -0.74f, -2.24f, -1.68f, -3.2f, -2.4f),
                            PathNode.CurveTo(16.8f, 16.54f, 16.4f, 17.08f, 16.0f, 17.61f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(20.4f, 5.6f),
                            PathNode.CurveTo(20.0f, 5.07f, 19.6f, 4.53f, 19.2f, 4.0f),
                            PathNode.RelativeCurveTo(-0.99f, 0.74f, -2.24f, 1.68f, -3.2f, 2.4f),
                            PathNode.RelativeCurveTo(0.4f, 0.53f, 0.8f, 1.07f, 1.2f, 1.6f),
                            PathNode.CurveTo(18.16f, 7.28f, 19.41f, 6.35f, 20.4f, 5.6f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.0f, 9.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(1.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(1.0f),
                            PathNode.RelativeLineTo(5.0f, 3.0f),
                            PathNode.VerticalTo(6.0f),
                            PathNode.LineTo(8.0f, 9.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.Close,
                            PathNode.MoveTo(9.03f, 10.71f),
                            PathNode.LineTo(11.0f, 9.53f),
                            PathNode.RelativeVerticalTo(4.94f),
                            PathNode.RelativeLineTo(-1.97f, -1.18f),
                            PathNode.LineTo(8.55f, 13.0f),
                            PathNode.HorizontalTo(8.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-2.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeHorizontalTo(0.55f),
                            PathNode.LineTo(9.03f, 10.71f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(15.5f, 12.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.33f, -0.58f, -2.53f, -1.5f, -3.35f),
                            PathNode.RelativeVerticalTo(6.69f),
                            PathNode.CurveTo(14.92f, 14.53f, 15.5f, 13.33f, 15.5f, 12.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedCampaign = built
        return built
    }

private var cachedCampaign: ImageVector? = null

val Icons.Outlined.CloudOff: ImageVector
    get() {
        val cached = cachedCloudOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.CloudOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(24.0f, 15.0f),
                            PathNode.RelativeCurveTo(0.0f, -2.64f, -2.05f, -4.78f, -4.65f, -4.96f),
                            PathNode.CurveTo(18.67f, 6.59f, 15.64f, 4.0f, 12.0f, 4.0f),
                            PathNode.RelativeCurveTo(-1.33f, 0.0f, -2.57f, 0.36f, -3.65f, 0.97f),
                            PathNode.RelativeLineTo(1.49f, 1.49f),
                            PathNode.CurveTo(10.51f, 6.17f, 11.23f, 6.0f, 12.0f, 6.0f),
                            PathNode.RelativeCurveTo(3.04f, 0.0f, 5.5f, 2.46f, 5.5f, 5.5f),
                            PathNode.RelativeVerticalTo(0.5f),
                            PathNode.HorizontalTo(19.0f),
                            PathNode.RelativeCurveTo(1.66f, 0.0f, 3.0f, 1.34f, 3.0f, 3.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.99f, -0.48f, 1.85f, -1.21f, 2.4f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.RelativeCurveTo(1.09f, -0.92f, 1.8f, -2.27f, 1.8f, -3.81f),
                            PathNode.Close,
                            PathNode.MoveTo(4.41f, 3.86f),
                            PathNode.LineTo(3.0f, 5.27f),
                            PathNode.RelativeLineTo(2.77f, 2.77f),
                            PathNode.RelativeHorizontalTo(-0.42f),
                            PathNode.CurveTo(2.34f, 8.36f, 0.0f, 10.91f, 0.0f, 14.0f),
                            PathNode.RelativeCurveTo(0.0f, 3.31f, 2.69f, 6.0f, 6.0f, 6.0f),
                            PathNode.RelativeHorizontalTo(11.73f),
                            PathNode.RelativeLineTo(2.0f, 2.0f),
                            PathNode.RelativeLineTo(1.41f, -1.41f),
                            PathNode.LineTo(4.41f, 3.86f),
                            PathNode.Close,
                            PathNode.MoveTo(6.0f, 18.0f),
                            PathNode.RelativeCurveTo(-2.21f, 0.0f, -4.0f, -1.79f, -4.0f, -4.0f),
                            PathNode.RelativeReflectiveCurveTo(1.79f, -4.0f, 4.0f, -4.0f),
                            PathNode.RelativeHorizontalTo(1.73f),
                            PathNode.RelativeLineTo(8.0f, 8.0f),
                            PathNode.HorizontalTo(6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedCloudOff = built
        return built
    }

private var cachedCloudOff: ImageVector? = null

val Icons.Outlined.Code: ImageVector
    get() {
        val cached = cachedCode
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Code",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(9.4f, 16.6f),
                            PathNode.LineTo(4.8f, 12.0f),
                            PathNode.RelativeLineTo(4.6f, -4.6f),
                            PathNode.LineTo(8.0f, 6.0f),
                            PathNode.RelativeLineTo(-6.0f, 6.0f),
                            PathNode.RelativeLineTo(6.0f, 6.0f),
                            PathNode.RelativeLineTo(1.4f, -1.4f),
                            PathNode.Close,
                            PathNode.MoveTo(14.6f, 16.6f),
                            PathNode.RelativeLineTo(4.6f, -4.6f),
                            PathNode.RelativeLineTo(-4.6f, -4.6f),
                            PathNode.LineTo(16.0f, 6.0f),
                            PathNode.RelativeLineTo(6.0f, 6.0f),
                            PathNode.RelativeLineTo(-6.0f, 6.0f),
                            PathNode.RelativeLineTo(-1.4f, -1.4f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedCode = built
        return built
    }

private var cachedCode: ImageVector? = null

val Icons.Outlined.Construction: ImageVector
    get() {
        val cached = cachedConstruction
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.Construction",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.783f, 15.172f),
                            PathNode.RelativeLineTo(2.121f, -2.121f),
                            PathNode.RelativeLineTo(5.996f, 5.996f),
                            PathNode.RelativeLineTo(-2.121f, 2.121f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.5f, 10.0f),
                            PathNode.RelativeCurveTo(1.93f, 0.0f, 3.5f, -1.57f, 3.5f, -3.5f),
                            PathNode.RelativeCurveTo(0.0f, -0.58f, -0.16f, -1.12f, -0.41f, -1.6f),
                            PathNode.RelativeLineTo(-2.7f, 2.7f),
                            PathNode.LineTo(16.4f, 6.11f),
                            PathNode.RelativeLineTo(2.7f, -2.7f),
                            PathNode.CurveTo(18.62f, 3.16f, 18.08f, 3.0f, 17.5f, 3.0f),
                            PathNode.CurveTo(15.57f, 3.0f, 14.0f, 4.57f, 14.0f, 6.5f),
                            PathNode.RelativeCurveTo(0.0f, 0.41f, 0.08f, 0.8f, 0.21f, 1.16f),
                            PathNode.RelativeLineTo(-1.85f, 1.85f),
                            PathNode.RelativeLineTo(-1.78f, -1.78f),
                            PathNode.RelativeLineTo(0.71f, -0.71f),
                            PathNode.LineTo(9.88f, 5.61f),
                            PathNode.LineTo(12.0f, 3.49f),
                            PathNode.RelativeCurveTo(-1.17f, -1.17f, -3.07f, -1.17f, -4.24f, 0.0f),
                            PathNode.LineTo(4.22f, 7.03f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.HorizontalTo(2.81f),
                            PathNode.LineTo(2.1f, 9.15f),
                            PathNode.RelativeLineTo(3.54f, 3.54f),
                            PathNode.RelativeLineTo(0.71f, -0.71f),
                            PathNode.VerticalTo(9.15f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.RelativeLineTo(0.71f, -0.71f),
                            PathNode.RelativeLineTo(1.78f, 1.78f),
                            PathNode.RelativeLineTo(-7.41f, 7.41f),
                            PathNode.RelativeLineTo(2.12f, 2.12f),
                            PathNode.LineTo(16.34f, 9.79f),
                            PathNode.CurveTo(16.7f, 9.92f, 17.09f, 10.0f, 17.5f, 10.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedConstruction = built
        return built
    }

private var cachedConstruction: ImageVector? = null

val Icons.Outlined.DeleteOutline: ImageVector
    get() {
        val cached = cachedDeleteOutline
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Outlined.DeleteOutline",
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
                            PathNode.LineTo(18.0f, 7.0f),
                            PathNode.LineTo(6.0f, 7.0f),
                            PathNode.RelativeVerticalTo(12.0f),
                            PathNode.Close,
                            PathNode.MoveTo(8.0f, 9.0f),
                            PathNode.RelativeHorizontalTo(8.0f),
                            PathNode.RelativeVerticalTo(10.0f),
                            PathNode.LineTo(8.0f, 19.0f),
                            PathNode.LineTo(8.0f, 9.0f),
                            PathNode.Close,
                            PathNode.MoveTo(15.5f, 4.0f),
                            PathNode.RelativeLineTo(-1.0f, -1.0f),
                            PathNode.RelativeHorizontalTo(-5.0f),
                            PathNode.RelativeLineTo(-1.0f, 1.0f),
                            PathNode.LineTo(5.0f, 4.0f),
                            PathNode.RelativeVerticalTo(2.0f),
                            PathNode.RelativeHorizontalTo(14.0f),
                            PathNode.LineTo(19.0f, 4.0f),
                            PathNode.RelativeHorizontalTo(-3.5f),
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
