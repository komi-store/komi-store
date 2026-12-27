package zed.rainxch.core.domain.model.appearance

// How the strokes on the Rain paper behave while a page scrolls.
enum class RainMotion {
    STILL,
    GENTLE,
    LIVELY,
    ;

    companion object {
        fun fromName(name: String?): RainMotion = entries.firstOrNull { it.name == name } ?: GENTLE
    }
}
