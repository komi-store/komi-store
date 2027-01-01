package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.util.AttributeKey
import zed.rainxch.core.domain.model.mirror.TrafficKind

val NO_MIRROR_REWRITE: AttributeKey<Boolean> = AttributeKey("NoMirrorRewrite")

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_MIN = 500
private const val HTTP_SERVER_ERROR_MAX = 599

fun HttpClient.installMirrorRewrite() {
    plugin(HttpSend).intercept { request ->
        val rewritten = rewriteRequestIfEligible(request)
        // Physical egress credential isolation: strip GitHub auth headers for every non-official host,
        // even when NO_MIRROR_REWRITE is set and DefaultRequest ran after the caller's builder.
        if (request.url.host.lowercase() !in OFFICIAL_GITHUB_HOSTS) {
            request.headers.remove(HttpHeaders.Authorization)
            request.headers.remove(GITHUB_API_VERSION_HEADER)
        }
        val call = execute(request)
        if (rewritten != null) {
            recordRewrittenOutcome(rewritten.first, rewritten.second, call.response.status)
        }
        call
    }
}

@Suppress("ReturnCount")
private suspend fun rewriteRequestIfEligible(request: HttpRequestBuilder): Pair<TrafficKind, String>? {
    if (request.attributes.contains(NO_MIRROR_REWRITE)) return null
    val original = request.url.buildString()
    if (!MirrorRewriter.shouldRewrite(original)) return null
    val kind = MirrorRewriter.classify(original) ?: return null
    ProxyManager.awaitRoutePlanReady()
    val route = ProxyManager.allowedRoutes(kind).firstOrNull()?.takeIf { it.isMirror } ?: return null
    val template = route.urlTemplate ?: return null
    val rewrittenUrl = MirrorRewriter.applyTemplate(template, original)?.let { runCatching { Url(it) }.getOrNull() }
    return rewrittenUrl?.let { target ->
        request.url.takeFrom(target)
        kind to route.id
    }
}

private fun recordRewrittenOutcome(
    kind: TrafficKind,
    routeId: String,
    status: HttpStatusCode,
) {
    val code = status.value
    when {
        status.isSuccess() -> {
            ProxyManager.markRouteSucceeded(kind, routeId)
        }

        code == HTTP_TOO_MANY_REQUESTS || code in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX -> {
            ProxyManager.clearStickyRoute(kind, routeId)
        }
    }
}
