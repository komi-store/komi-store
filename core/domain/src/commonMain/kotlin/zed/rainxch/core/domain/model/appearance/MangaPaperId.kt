package zed.rainxch.core.domain.model.appearance

enum class MangaPaperId {
    DAY,
    DUSK,

    // Shown as Rain; the name stays because it is what saved settings hold.
    NORD,
    NIGHT,
    ;

    companion object {
        fun fromName(name: String?): MangaPaperId = entries.firstOrNull { it.name == name } ?: DAY
    }
}
