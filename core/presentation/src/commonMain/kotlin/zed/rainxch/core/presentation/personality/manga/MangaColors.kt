package zed.rainxch.core.presentation.personality.manga

import androidx.compose.ui.graphics.Color
import zed.rainxch.core.presentation.personality.model.PersonalityColors

private data class AccentInk(
    val fill: Color,
    val onFill: Color,
    val text: Color,
)

private data class PaperInk(
    val page: Color,
    val panel: Color,
    val well: Color,
    val ink: Color,
    val muted: Color,
    val line: Color,
    val controlLine: Color,
    val shadow: Color,
    val scrim: Color,
    val error: Color,
    val onError: Color,
    val screentoneOpacity: Float,
    val gridOpacity: Float,
    val crimson: AccentInk,
    val cobalt: AccentInk,
    val sun: AccentInk,
    val frost: AccentInk,
)

// Controls take the muted ink for their edge, so the panels keep the strongest line.
private val DayInk =
    PaperInk(
        page = Color(0xFFF1EADC),
        panel = Color(0xFFFAF5EA),
        well = Color(0xFFE7DEC9),
        ink = Color(0xFF1B150D),
        muted = Color(0xFF5E5546),
        line = Color(0xFF1B150D),
        controlLine = Color(0xFF5E5546),
        shadow = Color(0xFF1B150D),
        scrim = Color(0xFF1B150D),
        error = Color(0xFFA01A14),
        onError = Color(0xFFFFFFFF),
        screentoneOpacity = 0.16f,
        gridOpacity = 0.09f,
        crimson = AccentInk(Color(0xFFD8202A), Color(0xFFFFFFFF), Color(0xFFC1031C)),
        cobalt = AccentInk(Color(0xFF2F62EC), Color(0xFFFFFFFF), Color(0xFF2251DB)),
        sun = AccentInk(Color(0xFFF5A300), Color(0xFF1B150D), Color(0xFF835709)),
        frost = AccentInk(Color(0xFF88C0D0), Color(0xFF1B150D), Color(0xFF2F6675)),
    )

// Dusk and Rain are printed in dark ink: panels lighter than the page, wells darker than
// panels. Controls take the muted ink for their edge, since the dark line fades on a panel.
private val DuskInk =
    PaperInk(
        page = Color(0xFF33202D),
        panel = Color(0xFF46303F),
        well = Color(0xFF3A2734),
        ink = Color(0xFFFBEDE4),
        muted = Color(0xFFD3B9BC),
        line = Color(0xFF120910),
        controlLine = Color(0xFFD3B9BC),
        shadow = Color(0xFF120910),
        scrim = Color(0xFF120910),
        error = Color(0xFFFF9A90),
        onError = Color(0xFF120910),
        screentoneOpacity = 0f,
        gridOpacity = 0f,
        crimson = AccentInk(Color(0xFFDF5953), Color(0xFF120910), Color(0xFFFA8078)),
        cobalt = AccentInk(Color(0xFF5380EC), Color(0xFF120910), Color(0xFF79A2FE)),
        sun = AccentInk(Color(0xFFF5A300), Color(0xFF120910), Color(0xFFF5A300)),
        frost = AccentInk(Color(0xFF88C0D0), Color(0xFF120910), Color(0xFF88C0D0)),
    )

private val RainInk =
    PaperInk(
        page = Color(0xFF2E3440),
        panel = Color(0xFF424B5D),
        well = Color(0xFF363E4D),
        ink = Color(0xFFECEFF4),
        muted = Color(0xFFBAC4D6),
        line = Color(0xFF14171D),
        controlLine = Color(0xFFBAC4D6),
        shadow = Color(0xFF14171D),
        scrim = Color(0xFF14171D),
        error = Color(0xFFFFA3A9),
        onError = Color(0xFF14171D),
        screentoneOpacity = 0f,
        gridOpacity = 0f,
        crimson = AccentInk(Color(0xFFE8737D), Color(0xFF14171D), Color(0xFFFFA3A9)),
        cobalt = AccentInk(Color(0xFF6C99F6), Color(0xFF14171D), Color(0xFFA9C4FF)),
        sun = AccentInk(Color(0xFFEFB54A), Color(0xFF14171D), Color(0xFFF2C263)),
        frost = AccentInk(Color(0xFF88C0D0), Color(0xFF14171D), Color(0xFF9AD0DF)),
    )

private val NightInk =
    PaperInk(
        page = Color(0xFF0C0A07),
        panel = Color(0xFF1A150E),
        well = Color(0xFF2A2318),
        ink = Color(0xFFF0E9DA),
        muted = Color(0xFFAFA48F),
        line = Color(0xFFF0E9DA),
        controlLine = Color(0xFFF0E9DA),
        shadow = Color(0xFF4B4131),
        scrim = Color(0xFF000000),
        error = Color(0xFFFF8A80),
        onError = Color(0xFF1B150D),
        screentoneOpacity = 0f,
        gridOpacity = 0f,
        crimson = AccentInk(Color(0xFFD8202A), Color(0xFFFFFFFF), Color(0xFFFF7F76)),
        cobalt = AccentInk(Color(0xFF3565F0), Color(0xFFFFFFFF), Color(0xFF8FB0FF)),
        sun = AccentInk(Color(0xFFF5A300), Color(0xFF0C0A07), Color(0xFFF5A300)),
        frost = AccentInk(Color(0xFF88C0D0), Color(0xFF0C0A07), Color(0xFF88C0D0)),
    )

fun mangaColors(
    paper: MangaPaper,
    accent: MangaAccent,
): PersonalityColors {
    val ink =
        when (paper) {
            MangaPaper.DAY -> DayInk
            MangaPaper.DUSK -> DuskInk
            MangaPaper.NORD -> RainInk
            MangaPaper.NIGHT -> NightInk
        }
    val (fill, onFill, text) =
        when (accent) {
            MangaAccent.MONO -> AccentInk(fill = ink.ink, onFill = ink.page, text = ink.ink)
            MangaAccent.CRIMSON -> ink.crimson
            MangaAccent.COBALT -> ink.cobalt
            MangaAccent.SUN -> ink.sun
            MangaAccent.FROST -> ink.frost
        }
    return PersonalityColors(
        primary = text,
        onPrimary = onFill,
        primaryContainer = fill,
        onPrimaryContainer = onFill,
        background = ink.page,
        onBackground = ink.ink,
        surface = ink.panel,
        onSurface = ink.ink,
        surfaceVariant = ink.well,
        onSurfaceVariant = ink.muted,
        surfaceContainer = ink.panel,
        surfaceContainerHigh = ink.well,
        outline = ink.line,
        outlineVariant = ink.muted,
        divider = ink.ink.copy(alpha = 0.4f),
        error = ink.error,
        onError = ink.onError,
        shadow = ink.shadow,
        scrim = ink.scrim,
        screentoneOpacity = ink.screentoneOpacity,
        gridOpacity = ink.gridOpacity,
        primaryFill = fill,
        controlOutline = ink.controlLine,
    )
}
