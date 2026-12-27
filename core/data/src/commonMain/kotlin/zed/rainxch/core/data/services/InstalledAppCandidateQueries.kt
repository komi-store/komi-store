package zed.rainxch.core.data.services

import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.installation.DeviceApp

private const val MIN_COMPACT_QUERY_LENGTH = 3
private const val MAX_UNTEXTED_CANDIDATES = 2
private const val MIN_TOKEN_LENGTH = 3
private const val MIN_NAME_MATCH_LENGTH = 3
private const val MIN_PREFIX_MATCH_LENGTH = 4
private const val MIN_DESCRIPTION_MATCH_LENGTH = 5

internal fun buildQueries(label: String): List<String> {
    val cleaned =
        label
            .replace(Regex("[^\\p{L}\\p{N} ._]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    if (cleaned.isEmpty()) return emptyList()
    val queries = mutableListOf("$cleaned fork:true", "$cleaned android fork:true")
    val compact = cleaned.filter { it.isLetterOrDigit() }
    if (compact.length >= MIN_COMPACT_QUERY_LENGTH && cleaned.any { !it.isLetterOrDigit() }) {
        queries.add("$compact in:name fork:true")
    }
    return queries.distinct()
}

internal fun rankCandidates(
    label: String,
    repos: List<GithubRepoNetworkModel>,
    allowUntexted: Boolean,
): List<GithubRepoNetworkModel> {
    val labelNorm = normalizeName(label)
    val tokens = labelTokens(label)

    data class Ranked(
        val repo: GithubRepoNetworkModel,
        val index: Int,
        val exactName: Boolean,
        val nearName: Boolean,
        val tokenHits: Int,
        val labelInText: Boolean,
    )
    val ranked =
        repos.mapIndexed { index, repo ->
            val nameNorm = normalizeName(repo.name)
            val text = normalizeText("${repo.name} ${repo.owner.login} ${repo.description.orEmpty()}")
            val exact = labelNorm.isNotEmpty() && nameNorm == labelNorm
            val near =
                labelNorm.isNotEmpty() &&
                    (nameNorm.startsWith(labelNorm) || labelNorm.startsWith(nameNorm))
            val hits = tokens.count { it in text }
            val inText = text.contains(labelNorm) || nameNorm.contains(labelNorm)
            Ranked(repo, index, exact, near, hits, inText)
        }
    val matching = ranked.filter { it.exactName || it.nearName || it.tokenHits > 0 || it.labelInText }
    val chosen = matching.ifEmpty { if (allowUntexted) ranked.take(MAX_UNTEXTED_CANDIDATES) else emptyList() }
    return chosen
        .sortedWith(
            compareBy<Ranked> { if (it.exactName) 0 else 1 }
                .thenBy { if (it.nearName) 0 else 1 }
                .thenByDescending { it.tokenHits }
                .thenByDescending { if (it.labelInText) 1 else 0 }
                .thenBy { it.index },
        ).map { it.repo }
}

internal fun normalizeName(value: String): String = value.lowercase().filter { it.isLetterOrDigit() }

internal fun normalizeText(value: String): String = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

internal fun labelTokens(label: String): List<String> =
    normalizeText(label)
        .split(' ')
        .filter { it.isNotBlank() }
        .let { parts ->
            val long = parts.filter { it.length >= MIN_TOKEN_LENGTH }
            if (long.isNotEmpty()) long else parts
        }

internal fun appLabelIsUseful(app: DeviceApp): Boolean = app.appName.isNotBlank() && app.appName != app.packageName

@Suppress("ReturnCount")
internal fun labelMatchesRepo(
    label: String,
    repo: GithubRepoSummary,
): Boolean {
    val labelNorm = normalizeName(label)
    val repoNorm = normalizeName(repo.name)
    if (labelNorm.length < MIN_NAME_MATCH_LENGTH || repoNorm.length < MIN_NAME_MATCH_LENGTH) return false
    if (labelNorm == repoNorm) return true
    if (labelNorm.length >= MIN_PREFIX_MATCH_LENGTH &&
        (labelNorm.startsWith(repoNorm) || repoNorm.startsWith(labelNorm))
    ) {
        return true
    }
    val tokens = labelTokens(label)
    if (tokens.isNotEmpty() && tokens.all { it in repoNorm }) return true
    val description = normalizeText(repo.description.orEmpty())
    val labelText = normalizeText(label)
    return labelText.length >= MIN_DESCRIPTION_MATCH_LENGTH && description.contains(labelText)
}
