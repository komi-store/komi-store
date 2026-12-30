package zed.rainxch.search.data.utils

import zed.rainxch.core.data.dto.GithubRepoNetworkModel

// Copy of blockedTerms in komi-store-backend's GitHubSearchClient.kt. Change both together.
private val BLOCKED_TERMS =
    setOf(
        "nsfw",
        "porn",
        "pornography",
        "hentai",
        "e-hentai",
        "ehentai",
        "adult",
        "adult-content",
        "xxx",
        "erotic",
        "erotica",
        "sex",
        "nude",
        "nudes",
        "nudity",
        "lewd",
        "r18",
        "r-18",
        "rule34",
        "rule-34",
        "booru",
        "gelbooru",
        "danbooru",
        "nhentai",
        "hanime",
        "ecchi",
        "yaoi",
        "yuri",
        "doujin",
        "doujinshi",
        "onlyfans",
        "fansly",
        "chaturbate",
        "xvideos",
        "pornhub",
        "xhamster",
        "xnxx",
        "redtube",
        "cam-girl",
        "camgirl",
        "fetish",
        "bdsm",
        "harem",
        "waifu",
        "18+",
    )

internal fun GithubRepoNetworkModel.isBlocked(): Boolean =
    topics.orEmpty().any { it.lowercase() in BLOCKED_TERMS } ||
        description.orEmpty().hasBlockedTerm()

internal fun String.hasBlockedTerm(): Boolean {
    val lower = lowercase()
    return BLOCKED_TERMS.any { it in lower }
}
