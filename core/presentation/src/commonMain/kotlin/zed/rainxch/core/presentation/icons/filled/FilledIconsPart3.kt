@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.Error: ImageVector
    get() {
        val cached = cachedError
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Error",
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
        cachedError = built
        return built
    }

private var cachedError: ImageVector? = null

val Icons.Filled.ExpandLess: ImageVector
    get() {
        val cached = cachedExpandLess
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.ExpandLess",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 8.0f),
                            PathNode.RelativeLineTo(-6.0f, 6.0f),
                            PathNode.RelativeLineTo(1.41f, 1.41f),
                            PathNode.LineTo(12.0f, 10.83f),
                            PathNode.RelativeLineTo(4.59f, 4.58f),
                            PathNode.LineTo(18.0f, 14.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExpandLess = built
        return built
    }

private var cachedExpandLess: ImageVector? = null

val Icons.Filled.ExpandMore: ImageVector
    get() {
        val cached = cachedExpandMore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.ExpandMore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(16.59f, 8.59f),
                            PathNode.LineTo(12.0f, 13.17f),
                            PathNode.LineTo(7.41f, 8.59f),
                            PathNode.LineTo(6.0f, 10.0f),
                            PathNode.RelativeLineTo(6.0f, 6.0f),
                            PathNode.RelativeLineTo(6.0f, -6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExpandMore = built
        return built
    }

private var cachedExpandMore: ImageVector? = null

val Icons.Filled.Explore: ImageVector
    get() {
        val cached = cachedExplore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Explore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 10.9f),
                            PathNode.RelativeCurveTo(-0.61f, 0.0f, -1.1f, 0.49f, -1.1f, 1.1f),
                            PathNode.RelativeReflectiveCurveTo(0.49f, 1.1f, 1.1f, 1.1f),
                            PathNode.RelativeCurveTo(0.61f, 0.0f, 1.1f, -0.49f, 1.1f, -1.1f),
                            PathNode.RelativeReflectiveCurveTo(-0.49f, -1.1f, -1.1f, -1.1f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.CurveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f),
                            PathNode.RelativeReflectiveCurveTo(4.48f, 10.0f, 10.0f, 10.0f),
                            PathNode.RelativeReflectiveCurveTo(10.0f, -4.48f, 10.0f, -10.0f),
                            PathNode.ReflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f),
                            PathNode.Close,
                            PathNode.MoveTo(14.19f, 14.19f),
                            PathNode.LineTo(6.0f, 18.0f),
                            PathNode.RelativeLineTo(3.81f, -8.19f),
                            PathNode.LineTo(18.0f, 6.0f),
                            PathNode.RelativeLineTo(-3.81f, 8.19f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedExplore = built
        return built
    }

private var cachedExplore: ImageVector? = null

val Icons.Filled.FilterAlt: ImageVector
    get() {
        val cached = cachedFilterAlt
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.FilterAlt",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(4.25f, 5.61f),
                            PathNode.CurveTo(6.27f, 8.2f, 10.0f, 13.0f, 10.0f, 13.0f),
                            PathNode.RelativeVerticalTo(6.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.55f, 0.45f, 1.0f, 1.0f, 1.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeCurveTo(0.55f, 0.0f, 1.0f, -0.45f, 1.0f, -1.0f),
                            PathNode.RelativeVerticalTo(-6.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.0f, 3.72f, -4.8f, 5.74f, -7.39f),
                            PathNode.CurveTo(20.25f, 4.95f, 19.78f, 4.0f, 18.95f, 4.0f),
                            PathNode.HorizontalTo(5.04f),
                            PathNode.CurveTo(4.21f, 4.0f, 3.74f, 4.95f, 4.25f, 5.61f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFilterAlt = built
        return built
    }

private var cachedFilterAlt: ImageVector? = null

val Icons.Filled.Fingerprint: ImageVector
    get() {
        val cached = cachedFingerprint
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Fingerprint",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(17.81f, 4.47f),
                            PathNode.RelativeCurveTo(-0.08f, 0.0f, -0.16f, -0.02f, -0.23f, -0.06f),
                            PathNode.CurveTo(15.66f, 3.42f, 14.0f, 3.0f, 12.01f, 3.0f),
                            PathNode.RelativeCurveTo(-1.98f, 0.0f, -3.86f, 0.47f, -5.57f, 1.41f),
                            PathNode.RelativeCurveTo(-0.24f, 0.13f, -0.54f, 0.04f, -0.68f, -0.2f),
                            PathNode.RelativeCurveTo(-0.13f, -0.24f, -0.04f, -0.55f, 0.2f, -0.68f),
                            PathNode.CurveTo(7.82f, 2.52f, 9.86f, 2.0f, 12.01f, 2.0f),
                            PathNode.RelativeCurveTo(2.13f, 0.0f, 3.99f, 0.47f, 6.03f, 1.52f),
                            PathNode.RelativeCurveTo(0.25f, 0.13f, 0.34f, 0.43f, 0.21f, 0.67f),
                            PathNode.RelativeCurveTo(-0.09f, 0.18f, -0.26f, 0.28f, -0.44f, 0.28f),
                            PathNode.Close,
                            PathNode.MoveTo(3.5f, 9.72f),
                            PathNode.RelativeCurveTo(-0.1f, 0.0f, -0.2f, -0.03f, -0.29f, -0.09f),
                            PathNode.RelativeCurveTo(-0.23f, -0.16f, -0.28f, -0.47f, -0.12f, -0.7f),
                            PathNode.RelativeCurveTo(0.99f, -1.4f, 2.25f, -2.5f, 3.75f, -3.27f),
                            PathNode.CurveTo(9.98f, 4.04f, 14.0f, 4.03f, 17.15f, 5.65f),
                            PathNode.RelativeCurveTo(1.5f, 0.77f, 2.76f, 1.86f, 3.75f, 3.25f),
                            PathNode.RelativeCurveTo(0.16f, 0.22f, 0.11f, 0.54f, -0.12f, 0.7f),
                            PathNode.RelativeCurveTo(-0.23f, 0.16f, -0.54f, 0.11f, -0.7f, -0.12f),
                            PathNode.RelativeCurveTo(-0.9f, -1.26f, -2.04f, -2.25f, -3.39f, -2.94f),
                            PathNode.RelativeCurveTo(-2.87f, -1.47f, -6.54f, -1.47f, -9.4f, 0.01f),
                            PathNode.RelativeCurveTo(-1.36f, 0.7f, -2.5f, 1.7f, -3.4f, 2.96f),
                            PathNode.RelativeCurveTo(-0.08f, 0.14f, -0.23f, 0.21f, -0.39f, 0.21f),
                            PathNode.Close,
                            PathNode.MoveTo(9.75f, 21.79f),
                            PathNode.RelativeCurveTo(-0.13f, 0.0f, -0.26f, -0.05f, -0.35f, -0.15f),
                            PathNode.RelativeCurveTo(-0.87f, -0.87f, -1.34f, -1.43f, -2.01f, -2.64f),
                            PathNode.RelativeCurveTo(-0.69f, -1.23f, -1.05f, -2.73f, -1.05f, -4.34f),
                            PathNode.RelativeCurveTo(0.0f, -2.97f, 2.54f, -5.39f, 5.66f, -5.39f),
                            PathNode.RelativeReflectiveCurveTo(5.66f, 2.42f, 5.66f, 5.39f),
                            PathNode.RelativeCurveTo(0.0f, 0.28f, -0.22f, 0.5f, -0.5f, 0.5f),
                            PathNode.RelativeReflectiveCurveTo(-0.5f, -0.22f, -0.5f, -0.5f),
                            PathNode.RelativeCurveTo(0.0f, -2.42f, -2.09f, -4.39f, -4.66f, -4.39f),
                            PathNode.RelativeCurveTo(-2.57f, 0.0f, -4.66f, 1.97f, -4.66f, 4.39f),
                            PathNode.RelativeCurveTo(0.0f, 1.44f, 0.32f, 2.77f, 0.93f, 3.85f),
                            PathNode.RelativeCurveTo(0.64f, 1.15f, 1.08f, 1.64f, 1.85f, 2.42f),
                            PathNode.RelativeCurveTo(0.19f, 0.2f, 0.19f, 0.51f, 0.0f, 0.71f),
                            PathNode.RelativeCurveTo(-0.11f, 0.1f, -0.24f, 0.15f, -0.37f, 0.15f),
                            PathNode.Close,
                            PathNode.MoveTo(16.92f, 19.94f),
                            PathNode.RelativeCurveTo(-1.19f, 0.0f, -2.24f, -0.3f, -3.1f, -0.89f),
                            PathNode.RelativeCurveTo(-1.49f, -1.01f, -2.38f, -2.65f, -2.38f, -4.39f),
                            PathNode.RelativeCurveTo(0.0f, -0.28f, 0.22f, -0.5f, 0.5f, -0.5f),
                            PathNode.RelativeReflectiveCurveTo(0.5f, 0.22f, 0.5f, 0.5f),
                            PathNode.RelativeCurveTo(0.0f, 1.41f, 0.72f, 2.74f, 1.94f, 3.56f),
                            PathNode.RelativeCurveTo(0.71f, 0.48f, 1.54f, 0.71f, 2.54f, 0.71f),
                            PathNode.RelativeCurveTo(0.24f, 0.0f, 0.64f, -0.03f, 1.04f, -0.1f),
                            PathNode.RelativeCurveTo(0.27f, -0.05f, 0.53f, 0.13f, 0.58f, 0.41f),
                            PathNode.RelativeCurveTo(0.05f, 0.27f, -0.13f, 0.53f, -0.41f, 0.58f),
                            PathNode.RelativeCurveTo(-0.57f, 0.11f, -1.07f, 0.12f, -1.21f, 0.12f),
                            PathNode.Close,
                            PathNode.MoveTo(14.91f, 22.0f),
                            PathNode.RelativeCurveTo(-0.04f, 0.0f, -0.09f, -0.01f, -0.13f, -0.02f),
                            PathNode.RelativeCurveTo(-1.59f, -0.44f, -2.63f, -1.03f, -3.72f, -2.1f),
                            PathNode.RelativeCurveTo(-1.4f, -1.39f, -2.17f, -3.24f, -2.17f, -5.22f),
                            PathNode.RelativeCurveTo(0.0f, -1.62f, 1.38f, -2.94f, 3.08f, -2.94f),
                            PathNode.RelativeCurveTo(1.7f, 0.0f, 3.08f, 1.32f, 3.08f, 2.94f),
                            PathNode.RelativeCurveTo(0.0f, 1.07f, 0.93f, 1.94f, 2.08f, 1.94f),
                            PathNode.RelativeReflectiveCurveTo(2.08f, -0.87f, 2.08f, -1.94f),
                            PathNode.RelativeCurveTo(0.0f, -3.77f, -3.25f, -6.83f, -7.25f, -6.83f),
                            PathNode.RelativeCurveTo(-2.84f, 0.0f, -5.44f, 1.58f, -6.61f, 4.03f),
                            PathNode.RelativeCurveTo(-0.39f, 0.81f, -0.59f, 1.76f, -0.59f, 2.8f),
                            PathNode.RelativeCurveTo(0.0f, 0.78f, 0.07f, 2.01f, 0.67f, 3.61f),
                            PathNode.RelativeCurveTo(0.1f, 0.26f, -0.03f, 0.55f, -0.29f, 0.64f),
                            PathNode.RelativeCurveTo(-0.26f, 0.1f, -0.55f, -0.04f, -0.64f, -0.29f),
                            PathNode.RelativeCurveTo(-0.49f, -1.31f, -0.73f, -2.61f, -0.73f, -3.96f),
                            PathNode.RelativeCurveTo(0.0f, -1.2f, 0.23f, -2.29f, 0.68f, -3.24f),
                            PathNode.RelativeCurveTo(1.33f, -2.79f, 4.28f, -4.6f, 7.51f, -4.6f),
                            PathNode.RelativeCurveTo(4.55f, 0.0f, 8.25f, 3.51f, 8.25f, 7.83f),
                            PathNode.RelativeCurveTo(0.0f, 1.62f, -1.38f, 2.94f, -3.08f, 2.94f),
                            PathNode.RelativeReflectiveCurveTo(-3.08f, -1.32f, -3.08f, -2.94f),
                            PathNode.RelativeCurveTo(0.0f, -1.07f, -0.93f, -1.94f, -2.08f, -1.94f),
                            PathNode.RelativeReflectiveCurveTo(-2.08f, 0.87f, -2.08f, 1.94f),
                            PathNode.RelativeCurveTo(0.0f, 1.71f, 0.66f, 3.31f, 1.87f, 4.51f),
                            PathNode.RelativeCurveTo(0.95f, 0.94f, 1.86f, 1.46f, 3.27f, 1.85f),
                            PathNode.RelativeCurveTo(0.27f, 0.07f, 0.42f, 0.35f, 0.35f, 0.61f),
                            PathNode.RelativeCurveTo(-0.05f, 0.23f, -0.26f, 0.38f, -0.47f, 0.38f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFingerprint = built
        return built
    }

private var cachedFingerprint: ImageVector? = null

val Icons.Filled.Flag: ImageVector
    get() {
        val cached = cachedFlag
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Flag",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(14.4f, 6.0f),
                            PathNode.LineTo(14.0f, 4.0f),
                            PathNode.HorizontalTo(5.0f),
                            PathNode.RelativeVerticalTo(17.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-7.0f),
                            PathNode.RelativeHorizontalTo(5.6f),
                            PathNode.RelativeLineTo(0.4f, 2.0f),
                            PathNode.RelativeHorizontalTo(7.0f),
                            PathNode.VerticalTo(6.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFlag = built
        return built
    }

private var cachedFlag: ImageVector? = null

val Icons.Filled.Folder: ImageVector
    get() {
        val cached = cachedFolder
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Folder",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(10.0f, 4.0f),
                            PathNode.HorizontalTo(4.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -1.99f, 0.9f, -1.99f, 2.0f),
                            PathNode.LineTo(2.0f, 18.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f),
                            PathNode.RelativeHorizontalTo(16.0f),
                            PathNode.RelativeCurveTo(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f),
                            PathNode.VerticalTo(8.0f),
                            PathNode.RelativeCurveTo(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f),
                            PathNode.RelativeHorizontalTo(-8.0f),
                            PathNode.RelativeLineTo(-2.0f, -2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedFolder = built
        return built
    }

private var cachedFolder: ImageVector? = null
