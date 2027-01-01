@file:Suppress("MatchingDeclarationName")

package zed.rainxch.core.data.network.interceptor

import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import zed.rainxch.core.domain.repository.UserSessionRepository

class UnauthorizedInterceptorConfig {
    var userSessionRepository: UserSessionRepository? = null
}

val UnauthorizedInterceptor =
    createClientPlugin("UnauthorizedInterceptor", ::UnauthorizedInterceptorConfig) {
        val userSessionRepository =
            requireNotNull(pluginConfig.userSessionRepository) {
                "AuthenticationState must be provided"
            }
        onResponse { response ->
            val tokenKey = extractBearerToken(response.call.request.headers[HttpHeaders.Authorization])
            if (response.status == HttpStatusCode.Unauthorized) {
                userSessionRepository.notifySessionExpired(tokenKey)
            } else {
                userSessionRepository.notifyRequestSucceeded(tokenKey)
            }
        }
    }

private fun extractBearerToken(headerValue: String?): String? {
    if (headerValue.isNullOrEmpty()) return null
    val trimmed = headerValue.trim()
    val withoutScheme =
        when {
            trimmed.startsWith("Bearer ", ignoreCase = true) -> {
                trimmed.substring("Bearer ".length)
            }

            trimmed.startsWith("token ", ignoreCase = true) -> {
                trimmed.substring("token ".length)
            }

            else -> {
                trimmed
            }
        }
    return withoutScheme.trim().takeIf { it.isNotEmpty() }
}
