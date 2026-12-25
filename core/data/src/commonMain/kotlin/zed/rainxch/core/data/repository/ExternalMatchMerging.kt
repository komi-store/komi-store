package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion

// A signing key identifies the developer, not the app, and the fingerprint
// table maps one key to a single repo. Fingerprint-only evidence therefore
// stays below the auto-link threshold (0.85 in ExternalImportViewModel) so
// the user confirms the link, while still being pre-selected for review.
internal const val FINGERPRINT_ONLY_CONFIDENCE = 0.65

internal fun mergeMatchSuggestions(suggestions: List<RepoMatchSuggestion>): List<RepoMatchSuggestion> =
    suggestions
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
        }.sortedByDescending { it.confidence }

internal fun suggestionKey(suggestion: RepoMatchSuggestion): String =
    "${suggestion.sourceHost ?: "github"}|${suggestion.owner}/${suggestion.repo}"
