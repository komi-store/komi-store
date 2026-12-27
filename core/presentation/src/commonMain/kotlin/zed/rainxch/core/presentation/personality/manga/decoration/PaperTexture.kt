package zed.rainxch.core.presentation.personality.manga.decoration

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import zed.rainxch.core.presentation.personality.MangaPersonality
import zed.rainxch.core.presentation.personality.manga.MangaPaper
import kotlin.math.hypot
import kotlin.math.roundToInt

// Each paper is printed with one mark: Day a ruled grid, Dusk halftone dots, Rain slanted strokes,
// Night nothing. The mark covers the page and sits in the top corner of cards and sheets.

// tan of 13 degrees: how far a stroke leans left for each step down.
private const val RAIN_SLANT = 0.23f
private const val RAIN_ALPHA = 0.5f
private const val DUSK_ALPHA = 0.5f
private const val DUSK_FADE_END = 0.6f
private const val DAY_CORNER_ALPHA = 0.13f
private const val DARK_CORNER_ALPHA = 0.4f
private const val HALFTONE_SQUASH = 1.2f
private const val HALFTONE_MIN_DOT = 0.1f

private val CornerWidth = 130.dp
private val CornerHeight = 96.dp

private class Stroke(
    val x: Float,
    val y: Float,
    val length: Float,
)

private val RainStrokes =
    listOf(
        Stroke(6f, 55f, 98f),
        Stroke(19f, 238f, 112f),
        Stroke(32f, 33f, 43f),
        Stroke(44f, 135f, 88f),
        Stroke(56f, 93f, 72f),
        Stroke(70f, 12f, 40f),
        Stroke(80f, 180f, 95f),
        Stroke(91f, 90f, 64f),
        Stroke(105f, 223f, 100f),
        Stroke(118f, 223f, 59f),
        Stroke(127f, 258f, 63f),
        Stroke(140f, 187f, 110f),
        Stroke(153f, 242f, 108f),
        Stroke(163f, 67f, 101f),
        Stroke(177f, 234f, 103f),
    )

private val RainCornerStrokes =
    listOf(
        Stroke(8f, 0f, 58f),
        Stroke(15f, 0f, 12f),
        Stroke(24f, 0f, 14f),
        Stroke(36f, 0f, 9f),
        Stroke(43f, 0f, 13f),
        Stroke(56f, 0f, 10f),
        Stroke(67f, 0f, 7f),
        Stroke(74f, 0f, 11f),
        Stroke(89f, 0f, 6f),
    )

internal fun Modifier.paperPage(
    personality: MangaPersonality,
    scroll: PaperScroll,
): Modifier =
    drawWithCache {
        val colors = personality.colors
        when (personality.paper) {
            MangaPaper.DAY -> {
                val tile = gridTile(colors.outline.copy(alpha = colors.gridOpacity))
                onDrawBehind { drawPaper(tile, y = scroll.page) }
            }

            MangaPaper.DUSK -> {
                val tile = dotTile(colors.outline.copy(alpha = DUSK_ALPHA))
                val end = size.height * DUSK_FADE_END
                val fade = Brush.verticalGradient(listOf(colors.background.copy(alpha = 0f), colors.background), endY = end)
                onDrawBehind {
                    clipRect(bottom = end) {
                        drawPaper(tile, y = scroll.page)
                        drawRect(fade)
                    }
                }
            }

            MangaPaper.NORD -> {
                val tile = rainTile(colors.outline.copy(alpha = RAIN_ALPHA))
                val mirror = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
                onDrawBehind {
                    scale(scaleX = mirror, scaleY = 1f) {
                        if (scroll.falls) {
                            drawPaper(tile, x = -scroll.fall * RAIN_SLANT, y = scroll.fall)
                        } else {
                            drawPaper(tile, y = scroll.page)
                        }
                    }
                }
            }

            MangaPaper.NIGHT -> {
                onDrawBehind {}
            }
        }
    }

// One image per paper, shared by every card, so a list of cards does not bake its own copies.
private val cornerMarks = mutableMapOf<Pair<MangaPaper, Float>, ImageBitmap>()

internal fun Modifier.paperCorner(
    personality: MangaPersonality,
    boost: Float = 1f,
): Modifier {
    val paper = personality.paper
    if (paper == MangaPaper.NIGHT) return this
    val opacity = if (paper == MangaPaper.DAY) DAY_CORNER_ALPHA else DARK_CORNER_ALPHA
    return drawWithCache {
        val mark = cornerMarks.getOrPut(paper to density) { cornerMark(paper, personality.colors.outline) }
        val mirror = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
        onDrawBehind {
            clipRect {
                scale(scaleX = mirror, scaleY = 1f) {
                    drawImage(
                        image = mark,
                        topLeft = Offset(size.width - mark.width, 0f),
                        alpha = (opacity * boost).coerceAtMost(1f),
                    )
                }
            }
        }
    }
}

private class PaperTile(
    val width: Int,
    val height: Int,
    val brush: ShaderBrush,
)

// Baked once and tiled by a shader, so a frame costs one drawRect however far the page moved.
private inline fun CacheDrawScope.paperTile(
    width: Dp,
    height: Dp,
    draw: Canvas.(Paint) -> Unit,
): PaperTile {
    val image = ImageBitmap(width.roundToPx(), height.roundToPx())
    Canvas(image).draw(Paint().apply { isAntiAlias = true })
    return PaperTile(image.width, image.height, ShaderBrush(ImageShader(image, TileMode.Repeated, TileMode.Repeated)))
}

private fun DrawScope.drawPaper(
    tile: PaperTile,
    x: Float = 0f,
    y: Float,
) {
    clipRect {
        translate(
            left = (x.roundToInt().mod(tile.width) - tile.width).toFloat(),
            top = (y.roundToInt().mod(tile.height) - tile.height).toFloat(),
        ) {
            drawRect(brush = tile.brush, size = Size(size.width + tile.width, size.height + tile.height))
        }
    }
}

private fun CacheDrawScope.gridTile(ink: Color): PaperTile =
    paperTile(width = 26.dp, height = 26.dp) { paint ->
        val line = 1.dp.roundToPx().toFloat()
        val side = 26.dp.roundToPx().toFloat()
        paint.color = ink
        drawRect(left = 0f, top = 0f, right = side, bottom = line, paint = paint)
        drawRect(left = 0f, top = line, right = line, bottom = side, paint = paint)
    }

private fun CacheDrawScope.dotTile(ink: Color): PaperTile =
    paperTile(width = 9.dp, height = 9.dp) { paint ->
        val side = 9.dp.roundToPx().toFloat()
        val radius = 2.4.dp.toPx()
        paint.color = ink
        listOf(Offset.Zero, Offset(side, 0f), Offset(0f, side), Offset(side, side), Offset(side / 2f, side / 2f))
            .forEach { drawCircle(it, radius, paint) }
    }

// Strokes that cross an edge are drawn again one tile over, so the pattern repeats without a seam.
private fun CacheDrawScope.rainTile(ink: Color): PaperTile =
    paperTile(width = 192.dp, height = 300.dp) { paint ->
        val width = 192.dp.roundToPx()
        val height = 300.dp.roundToPx()
        paint.color = ink
        paint.strokeWidth = 1.dp.toPx()
        for (stroke in RainStrokes) {
            for (column in 0..1) {
                for (row in -1..0) {
                    val top = Offset(stroke.x.dp.toPx() + column * width, stroke.y.dp.toPx() + row * height)
                    drawLine(top, top + leaning(stroke.length.dp.toPx()), paint)
                }
            }
        }
    }

private fun leaning(length: Float): Offset = Offset(-length * RAIN_SLANT, length)

private fun CacheDrawScope.cornerMark(
    paper: MangaPaper,
    ink: Color,
): ImageBitmap {
    val image = ImageBitmap(CornerWidth.roundToPx(), CornerHeight.roundToPx())
    val canvas = Canvas(image)
    val paint =
        Paint().apply {
            isAntiAlias = true
            color = ink
        }
    if (paper == MangaPaper.NORD) {
        paint.strokeWidth = 1.25.dp.toPx()
        for (stroke in RainCornerStrokes) {
            val top = Offset(image.width - stroke.x.dp.toPx(), 0f)
            canvas.drawLine(top, top + leaning(stroke.length.dp.toPx()), paint)
        }
    } else {
        val dusk = paper == MangaPaper.DUSK
        canvas.drawHalftone(
            image = image,
            paint = paint,
            row = (if (dusk) 4.dp else 2.dp).toPx(),
            radius = (if (dusk) 3.1.dp else 1.25.dp).toPx(),
            reach = 100.dp.toPx(),
        )
    }
    return image
}

// Staggered dots that shrink away from the top right corner.
private fun Canvas.drawHalftone(
    image: ImageBitmap,
    paint: Paint,
    row: Float,
    radius: Float,
    reach: Float,
) {
    var line = 0
    while (line * row < image.height) {
        val y = line * row
        var x = if (line % 2 == 1) row else 0f
        while (x < image.width) {
            val dot = radius * (1f - hypot(x, y * HALFTONE_SQUASH) / reach)
            if (dot > radius * HALFTONE_MIN_DOT) drawCircle(Offset(image.width - x, y), dot, paint)
            x += row * 2f
        }
        line++
    }
}
