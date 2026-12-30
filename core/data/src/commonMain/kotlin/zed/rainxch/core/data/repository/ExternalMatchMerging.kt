package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion

// A signing key identifies the developer, not the app, so a key-only match stays below
// the auto-link threshold (0.85 in ExternalImportViewModel) and the user confirms it.
internal const val FINGERPRINT_ONLY_CONFIDENCE = 0.65

private val GENERIC_PACKAGE_ENDINGS = GENERIC_MATCH_TOKENS + setOf("app", "dev", "fdroid", "github")

internal fun mergeMatchSuggestions(
    candidate: ExternalAppCandidate,
    suggestions: List<RepoMatchSuggestion>,
): List<RepoMatchSuggestion> {
    // Repos signed with the same key tie on confidence, so the one named like the app goes first.
    val appNames = appNameTokens(candidate)
    return suggestions
        .groupBy { suggestionKey(it) }
        .values
        .map { group ->
            val corroborated = group.any { it.source != RepoMatchSource.FINGERPRINT }
            val best = group.maxBy { it.confidence }
            if (corroborated) {
                best
            } else {
                best.copy(confidence = minOf(best.confidence, FINGERPRINT_ONLY_CONFIDENCE))
            }
        }.sortedWith(
            compareByDescending<RepoMatchSuggestion> { it.confidence }
                .thenByDescending { normalizeMatchToken(it.repo) in appNames },
        )
}

private fun appNameTokens(candidate: ExternalAppCandidate): Set<String> {
    val label = normalizeMatchToken(candidate.appLabel)
    val packageEnding = normalizeMatchToken(candidate.packageName.substringAfterLast('.'))
    return setOfNotNull(
        label.takeIf { it.isNotEmpty() },
        packageEnding.takeIf { it.isNotEmpty() && it !in GENERIC_PACKAGE_ENDINGS },
    )
}

internal fun suggestionKey(suggestion: RepoMatchSuggestion): String =
    "${suggestion.sourceHost ?: "github"}|${suggestion.owner}/${suggestion.repo}"
