package zed.rainxch.core.presentation.personality.manga.decoration

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import zed.rainxch.core.domain.model.appearance.RainMotion
import zed.rainxch.core.presentation.utils.rememberSystemReducedMotion
import kotlin.math.abs

// Follows what the page scrolls, read only while drawing. The paper moves with the content; rain
// always falls down, whichever way the page goes, and only while it scrolls.
@Stable
internal class PaperScroll(
    private val fallPerScroll: Float,
    private val maxFall: Float,
) : NestedScrollConnection {
    var page by mutableFloatStateOf(0f)
        private set
    var fall by mutableFloatStateOf(0f)
        private set

    val falls: Boolean get() = fallPerScroll > 0f

    private var listScroll: Float? = null

    // Sits below pull to refresh, whose own pull would otherwise count as scrolling.
    val belowRefresh =
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                listScroll = consumed.y
                return Offset.Zero
            }
        }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        val scrolled = listScroll ?: consumed.y
        listScroll = null
        page += scrolled
        fall += (abs(scrolled) * fallPerScroll).coerceAtMost(maxFall)
        return Offset.Zero
    }
}

internal val LocalPaperScroll = staticCompositionLocalOf<PaperScroll?> { null }

@Composable
internal fun rememberPaperScroll(rain: RainMotion): PaperScroll {
    val motion = if (rememberSystemReducedMotion()) RainMotion.STILL else rain
    val density = LocalDensity.current
    return remember(motion, density) {
        with(density) {
            when (motion) {
                RainMotion.STILL -> PaperScroll(fallPerScroll = 0f, maxFall = 0f)
                RainMotion.GENTLE -> PaperScroll(fallPerScroll = 0.3f, maxFall = 6.dp.toPx())
                RainMotion.LIVELY -> PaperScroll(fallPerScroll = 0.7f, maxFall = 14.dp.toPx())
            }
        }
    }
}

@Composable
internal fun Modifier.scrollsPaperBelowRefresh(): Modifier {
    val scroll = LocalPaperScroll.current ?: return this
    return nestedScroll(scroll.belowRefresh)
}
