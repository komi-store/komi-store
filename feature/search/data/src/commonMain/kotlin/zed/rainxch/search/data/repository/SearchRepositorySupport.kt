package zed.rainxch.search.data.repository

import kotlinx.coroutines.CancellationException
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.utils.isLinuxInstaller
import zed.rainxch.core.domain.utils.isWindowsInstaller
import zed.rainxch.domain.model.ProgrammingLanguage
import zed.rainxch.domain.model.SortBy
import zed.rainxch.domain.model.SortOrder

@Suppress("LongParameterList")
internal fun searchCacheKey(
    query: String,
    platform: DiscoveryPlatform,
    language: ProgrammingLanguage,
    sortBy: SortBy,
    sortOrder: SortOrder,
    page: Int,
    credentialGeneration: String,
): String {
    val queryHash =
        query
            .trim()
            .lowercase()
            .hashCode()
            .toUInt()
            .toString(HEX_RADIX)
    return "search:$queryHash:${platform.name}:${language.name}:${sortBy.name}:${sortOrder.name}:" +
        "cred:$credentialGeneration:page$page"
}

private const val HEX_RADIX = 16

internal fun assetMatchesPlatform(
    nameRaw: String,
    platform: DiscoveryPlatform,
): Boolean {
    val name = nameRaw.lowercase()
    return when (platform) {
        DiscoveryPlatform.All -> {
            name.endsWith(".apk") ||
                isWindowsInstaller(name) ||
                name.endsWith(".dmg") || name.endsWith(".pkg") ||
                isLinuxInstaller(name) ||
                name.endsWith(".ipa")
        }

        DiscoveryPlatform.Android -> {
            name.endsWith(".apk")
        }

        DiscoveryPlatform.Windows -> {
            isWindowsInstaller(name)
        }

        DiscoveryPlatform.Macos -> {
            name.endsWith(".dmg") || name.endsWith(".pkg")
        }

        DiscoveryPlatform.Linux -> {
            isLinuxInstaller(name)
        }

        DiscoveryPlatform.Ios -> {
            name.endsWith(".ipa")
        }
    }
}

internal fun detectAvailablePlatforms(assetNames: List<String>): List<DiscoveryPlatform> =
    buildList {
        DiscoveryPlatform.entries
            .filter { it != DiscoveryPlatform.All }
            .forEach { platform ->
                if (assetNames.any { assetMatchesPlatform(it, platform) }) {
                    add(platform)
                }
            }
    }

internal fun DiscoveryPlatform.toExplorePlatformSlug(): String? =
    when (this) {
        DiscoveryPlatform.Android -> "android"
        DiscoveryPlatform.Windows -> "windows"
        DiscoveryPlatform.Macos -> "macos"
        DiscoveryPlatform.Linux -> "linux"
        DiscoveryPlatform.Ios -> "ios"
        DiscoveryPlatform.All -> null
    }

internal class ReleaseCheckTimeoutException : Exception("Release check timed out")

internal class ReleaseCheckTimeoutCancellationException : CancellationException()

internal fun HttpStatusException.toRateLimitExceptionOrNull(): RateLimitException? {
    if (!isRateLimitedResponse) return null
    return RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = resetEpochSeconds ?: 0L,
                resource = "search",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )
}

internal fun PaginatedDiscoveryRepositories.prepend(extra: List<GithubRepoSummary>): PaginatedDiscoveryRepositories {
    val existingIds = repos.mapTo(mutableSetOf()) { it.id }
    val deduped = extra.filter { it.id !in existingIds }
    if (deduped.isEmpty()) return this
    return copy(
        repos = deduped + repos,
        totalCount = totalCount?.plus(deduped.size),
    )
}

// Null while at least half of the checks were answered: single failures only leave out their own repos.
internal fun List<Result<Any?>>.failureToReport(): Throwable? {
    val unanswered = filter { it.getOrNull() == null }
    if (unanswered.size * 2 <= size) return null
    val failures = unanswered.mapNotNull { it.exceptionOrNull() }
    return failures.firstNotNullOfOrNull { it.asRefusal() } ?: failures.firstOrNull() ?: ReleaseCheckTimeoutException()
}

internal fun Throwable.asRefusal(): Exception? =
    when (this) {
        is GatewayAccessDeniedException -> this
        is RateLimitException -> this
        is HttpStatusException -> toRateLimitExceptionOrNull()
        else -> null
    }
