package zed.rainxch.core.presentation.utils

internal fun versionLabel(tag: String): String = if (tag.firstOrNull()?.isDigit() == true) "v$tag" else tag
