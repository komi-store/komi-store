@file:Suppress("MagicNumber", "UnusedReceiverParameter")

package zed.rainxch.core.presentation.icons.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.unit.dp

val Icons.Filled.UnfoldMore: ImageVector
    get() {
        val cached = cachedUnfoldMore
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.UnfoldMore",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 5.83f),
                            PathNode.LineTo(15.17f, 9.0f),
                            PathNode.RelativeLineTo(1.41f, -1.41f),
                            PathNode.LineTo(12.0f, 3.0f),
                            PathNode.LineTo(7.41f, 7.59f),
                            PathNode.LineTo(8.83f, 9.0f),
                            PathNode.LineTo(12.0f, 5.83f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 18.17f),
                            PathNode.LineTo(8.83f, 15.0f),
                            PathNode.RelativeLineTo(-1.41f, 1.41f),
                            PathNode.LineTo(12.0f, 21.0f),
                            PathNode.RelativeLineTo(4.59f, -4.59f),
                            PathNode.LineTo(15.17f, 15.0f),
                            PathNode.LineTo(12.0f, 18.17f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedUnfoldMore = built
        return built
    }

private var cachedUnfoldMore: ImageVector? = null

val Icons.Filled.Update: ImageVector
    get() {
        val cached = cachedUpdate
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Update",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(21.0f, 10.12f),
                            PathNode.RelativeHorizontalTo(-6.78f),
                            PathNode.RelativeLineTo(2.74f, -2.82f),
                            PathNode.RelativeCurveTo(-2.73f, -2.7f, -7.15f, -2.8f, -9.88f, -0.1f),
                            PathNode.RelativeCurveTo(-2.73f, 2.71f, -2.73f, 7.08f, 0.0f, 9.79f),
                            PathNode.RelativeReflectiveCurveTo(7.15f, 2.71f, 9.88f, 0.0f),
                            PathNode.CurveTo(18.32f, 15.65f, 19.0f, 14.08f, 19.0f, 12.1f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeCurveTo(0.0f, 1.98f, -0.88f, 4.55f, -2.64f, 6.29f),
                            PathNode.RelativeCurveTo(-3.51f, 3.48f, -9.21f, 3.48f, -12.72f, 0.0f),
                            PathNode.RelativeCurveTo(-3.5f, -3.47f, -3.53f, -9.11f, -0.02f, -12.58f),
                            PathNode.RelativeReflectiveCurveTo(9.14f, -3.47f, 12.65f, 0.0f),
                            PathNode.LineTo(21.0f, 3.0f),
                            PathNode.VerticalTo(10.12f),
                            PathNode.Close,
                            PathNode.MoveTo(12.5f, 8.0f),
                            PathNode.RelativeVerticalTo(4.25f),
                            PathNode.RelativeLineTo(3.5f, 2.08f),
                            PathNode.RelativeLineTo(-0.72f, 1.21f),
                            PathNode.LineTo(11.0f, 13.0f),
                            PathNode.VerticalTo(8.0f),
                            PathNode.HorizontalTo(12.5f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedUpdate = built
        return built
    }

private var cachedUpdate: ImageVector? = null

val Icons.Filled.Verified: ImageVector
    get() {
        val cached = cachedVerified
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Verified",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(23.0f, 12.0f),
                            PathNode.RelativeLineTo(-2.44f, -2.79f),
                            PathNode.RelativeLineTo(0.34f, -3.69f),
                            PathNode.RelativeLineTo(-3.61f, -0.82f),
                            PathNode.LineTo(15.4f, 1.5f),
                            PathNode.LineTo(12.0f, 2.96f),
                            PathNode.LineTo(8.6f, 1.5f),
                            PathNode.LineTo(6.71f, 4.69f),
                            PathNode.LineTo(3.1f, 5.5f),
                            PathNode.LineTo(3.44f, 9.2f),
                            PathNode.LineTo(1.0f, 12.0f),
                            PathNode.RelativeLineTo(2.44f, 2.79f),
                            PathNode.RelativeLineTo(-0.34f, 3.7f),
                            PathNode.RelativeLineTo(3.61f, 0.82f),
                            PathNode.LineTo(8.6f, 22.5f),
                            PathNode.RelativeLineTo(3.4f, -1.47f),
                            PathNode.RelativeLineTo(3.4f, 1.46f),
                            PathNode.RelativeLineTo(1.89f, -3.19f),
                            PathNode.RelativeLineTo(3.61f, -0.82f),
                            PathNode.RelativeLineTo(-0.34f, -3.69f),
                            PathNode.LineTo(23.0f, 12.0f),
                            PathNode.Close,
                            PathNode.MoveTo(10.09f, 16.72f),
                            PathNode.RelativeLineTo(-3.8f, -3.81f),
                            PathNode.RelativeLineTo(1.48f, -1.48f),
                            PathNode.RelativeLineTo(2.32f, 2.33f),
                            PathNode.RelativeLineTo(5.85f, -5.87f),
                            PathNode.RelativeLineTo(1.48f, 1.48f),
                            PathNode.LineTo(10.09f, 16.72f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVerified = built
        return built
    }

private var cachedVerified: ImageVector? = null

val Icons.Filled.VerifiedUser: ImageVector
    get() {
        val cached = cachedVerifiedUser
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.VerifiedUser",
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
                            PathNode.MoveTo(10.0f, 17.0f),
                            PathNode.RelativeLineTo(-4.0f, -4.0f),
                            PathNode.RelativeLineTo(1.41f, -1.41f),
                            PathNode.LineTo(10.0f, 14.17f),
                            PathNode.RelativeLineTo(6.59f, -6.59f),
                            PathNode.LineTo(18.0f, 9.0f),
                            PathNode.RelativeLineTo(-8.0f, 8.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVerifiedUser = built
        return built
    }

private var cachedVerifiedUser: ImageVector? = null

val Icons.Filled.Visibility: ImageVector
    get() {
        val cached = cachedVisibility
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.Visibility",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 4.5f),
                            PathNode.CurveTo(7.0f, 4.5f, 2.73f, 7.61f, 1.0f, 12.0f),
                            PathNode.RelativeCurveTo(1.73f, 4.39f, 6.0f, 7.5f, 11.0f, 7.5f),
                            PathNode.RelativeReflectiveCurveTo(9.27f, -3.11f, 11.0f, -7.5f),
                            PathNode.RelativeCurveTo(-1.73f, -4.39f, -6.0f, -7.5f, -11.0f, -7.5f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 17.0f),
                            PathNode.RelativeCurveTo(-2.76f, 0.0f, -5.0f, -2.24f, -5.0f, -5.0f),
                            PathNode.RelativeReflectiveCurveTo(2.24f, -5.0f, 5.0f, -5.0f),
                            PathNode.RelativeReflectiveCurveTo(5.0f, 2.24f, 5.0f, 5.0f),
                            PathNode.RelativeReflectiveCurveTo(-2.24f, 5.0f, -5.0f, 5.0f),
                            PathNode.Close,
                            PathNode.MoveTo(12.0f, 9.0f),
                            PathNode.RelativeCurveTo(-1.66f, 0.0f, -3.0f, 1.34f, -3.0f, 3.0f),
                            PathNode.RelativeReflectiveCurveTo(1.34f, 3.0f, 3.0f, 3.0f),
                            PathNode.RelativeReflectiveCurveTo(3.0f, -1.34f, 3.0f, -3.0f),
                            PathNode.RelativeReflectiveCurveTo(-1.34f, -3.0f, -3.0f, -3.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVisibility = built
        return built
    }

private var cachedVisibility: ImageVector? = null

val Icons.Filled.VisibilityOff: ImageVector
    get() {
        val cached = cachedVisibilityOff
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.VisibilityOff",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 7.0f),
                            PathNode.RelativeCurveTo(2.76f, 0.0f, 5.0f, 2.24f, 5.0f, 5.0f),
                            PathNode.RelativeCurveTo(0.0f, 0.65f, -0.13f, 1.26f, -0.36f, 1.83f),
                            PathNode.RelativeLineTo(2.92f, 2.92f),
                            PathNode.RelativeCurveTo(1.51f, -1.26f, 2.7f, -2.89f, 3.43f, -4.75f),
                            PathNode.RelativeCurveTo(-1.73f, -4.39f, -6.0f, -7.5f, -11.0f, -7.5f),
                            PathNode.RelativeCurveTo(-1.4f, 0.0f, -2.74f, 0.25f, -3.98f, 0.7f),
                            PathNode.RelativeLineTo(2.16f, 2.16f),
                            PathNode.CurveTo(10.74f, 7.13f, 11.35f, 7.0f, 12.0f, 7.0f),
                            PathNode.Close,
                            PathNode.MoveTo(2.0f, 4.27f),
                            PathNode.RelativeLineTo(2.28f, 2.28f),
                            PathNode.RelativeLineTo(0.46f, 0.46f),
                            PathNode.CurveTo(3.08f, 8.3f, 1.78f, 10.02f, 1.0f, 12.0f),
                            PathNode.RelativeCurveTo(1.73f, 4.39f, 6.0f, 7.5f, 11.0f, 7.5f),
                            PathNode.RelativeCurveTo(1.55f, 0.0f, 3.03f, -0.3f, 4.38f, -0.84f),
                            PathNode.RelativeLineTo(0.42f, 0.42f),
                            PathNode.LineTo(19.73f, 22.0f),
                            PathNode.LineTo(21.0f, 20.73f),
                            PathNode.LineTo(3.27f, 3.0f),
                            PathNode.LineTo(2.0f, 4.27f),
                            PathNode.Close,
                            PathNode.MoveTo(7.53f, 9.8f),
                            PathNode.RelativeLineTo(1.55f, 1.55f),
                            PathNode.RelativeCurveTo(-0.05f, 0.21f, -0.08f, 0.43f, -0.08f, 0.65f),
                            PathNode.RelativeCurveTo(0.0f, 1.66f, 1.34f, 3.0f, 3.0f, 3.0f),
                            PathNode.RelativeCurveTo(0.22f, 0.0f, 0.44f, -0.03f, 0.65f, -0.08f),
                            PathNode.RelativeLineTo(1.55f, 1.55f),
                            PathNode.RelativeCurveTo(-0.67f, 0.33f, -1.41f, 0.53f, -2.2f, 0.53f),
                            PathNode.RelativeCurveTo(-2.76f, 0.0f, -5.0f, -2.24f, -5.0f, -5.0f),
                            PathNode.RelativeCurveTo(0.0f, -0.79f, 0.2f, -1.53f, 0.53f, -2.2f),
                            PathNode.Close,
                            PathNode.MoveTo(11.84f, 9.02f),
                            PathNode.RelativeLineTo(3.15f, 3.15f),
                            PathNode.RelativeLineTo(0.02f, -0.16f),
                            PathNode.RelativeCurveTo(0.0f, -1.66f, -1.34f, -3.0f, -3.0f, -3.0f),
                            PathNode.RelativeLineTo(-0.17f, 0.01f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVisibilityOff = built
        return built
    }

private var cachedVisibilityOff: ImageVector? = null

val Icons.Filled.VpnKey: ImageVector
    get() {
        val cached = cachedVpnKey
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.VpnKey",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.65f, 10.0f),
                            PathNode.CurveTo(11.83f, 7.67f, 9.61f, 6.0f, 7.0f, 6.0f),
                            PathNode.RelativeCurveTo(-3.31f, 0.0f, -6.0f, 2.69f, -6.0f, 6.0f),
                            PathNode.RelativeReflectiveCurveTo(2.69f, 6.0f, 6.0f, 6.0f),
                            PathNode.RelativeCurveTo(2.61f, 0.0f, 4.83f, -1.67f, 5.65f, -4.0f),
                            PathNode.HorizontalTo(17.0f),
                            PathNode.RelativeVerticalTo(4.0f),
                            PathNode.RelativeHorizontalTo(4.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.RelativeHorizontalTo(2.0f),
                            PathNode.RelativeVerticalTo(-4.0f),
                            PathNode.HorizontalTo(12.65f),
                            PathNode.Close,
                            PathNode.MoveTo(7.0f, 14.0f),
                            PathNode.RelativeCurveTo(-1.1f, 0.0f, -2.0f, -0.9f, -2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(0.9f, -2.0f, 2.0f, -2.0f),
                            PathNode.RelativeReflectiveCurveTo(2.0f, 0.9f, 2.0f, 2.0f),
                            PathNode.RelativeReflectiveCurveTo(-0.9f, 2.0f, -2.0f, 2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedVpnKey = built
        return built
    }

private var cachedVpnKey: ImageVector? = null

val Icons.Filled.WarningAmber: ImageVector
    get() {
        val cached = cachedWarningAmber
        if (cached != null) {
            return cached
        }
        val built =
            ImageVector
                .Builder(
                    name = "Filled.WarningAmber",
                    defaultWidth = 24.0.dp,
                    defaultHeight = 24.0.dp,
                    viewportWidth = 24.0f,
                    viewportHeight = 24.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(12.0f, 5.99f),
                            PathNode.LineTo(19.53f, 19.0f),
                            PathNode.HorizontalTo(4.47f),
                            PathNode.LineTo(12.0f, 5.99f),
                            PathNode.MoveTo(12.0f, 2.0f),
                            PathNode.LineTo(1.0f, 21.0f),
                            PathNode.RelativeHorizontalTo(22.0f),
                            PathNode.LineTo(12.0f, 2.0f),
                            PathNode.LineTo(12.0f, 2.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.0f, 16.0f),
                            PathNode.RelativeLineTo(-2.0f, 0.0f),
                            PathNode.RelativeLineTo(0.0f, 2.0f),
                            PathNode.RelativeLineTo(2.0f, 0.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).addPath(
                    pathData =
                        listOf(
                            PathNode.MoveTo(13.0f, 10.0f),
                            PathNode.RelativeLineTo(-2.0f, 0.0f),
                            PathNode.RelativeLineTo(0.0f, 5.0f),
                            PathNode.RelativeLineTo(2.0f, 0.0f),
                            PathNode.Close,
                        ),
                    fill = SolidColor(Color.Black),
                    strokeLineWidth = 1.0f,
                    strokeLineJoin = StrokeJoin.Bevel,
                    strokeLineMiter = 1.0f,
                ).build()
        cachedWarningAmber = built
        return built
    }

private var cachedWarningAmber: ImageVector? = null
