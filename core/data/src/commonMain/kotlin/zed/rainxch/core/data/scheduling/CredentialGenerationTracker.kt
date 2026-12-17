package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.repository.HostTokenRepository

// Tracks credential generations without ever exposing raw tokens so logging in or rotating tokens
// immediately isolates previous anonymous or stale-session cooldowns and request windows.
internal class CredentialGenerationTracker(
    private val tokenStore: TokenStore,
    private val hostTokenRepository: HostTokenRepository,
    scope: CoroutineScope? = null,
) {
    private val state = MutableStateFlow(initialState())
    private val _changeGeneration = MutableStateFlow(0L)
    val changeGeneration: StateFlow<Long> = _changeGeneration.asStateFlow()

    init {
        if (scope != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                tokenStore.tokenFlow().collect { dto ->
                    applyGithubToken(dto?.accessToken)
                }
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                hostTokenRepository.observeAll().collect { tokens ->
                    applyForgejoTokens(tokens)
                }
            }
        }
    }

    fun githubCredentialGroup(): String {
        val snapshot = state.value
        return if (snapshot.githubAuthenticated) {
            "github-core:auth#${snapshot.githubGeneration}"
        } else {
            "github-core:anon"
        }
    }

    fun isGithubAuthenticated(): Boolean = state.value.githubAuthenticated

    fun forgejoCredentialGroup(host: String): String {
        val normalized = HostNames.normalize(host)
        val entry = state.value.forgejoHosts[normalized]
        return if (entry != null && entry.authenticated) {
            "forgejo:$normalized:auth#${entry.generation}"
        } else {
            "forgejo:$normalized:anon"
        }
    }

    internal fun applyGithubToken(rawToken: String?) {
        val token = rawToken?.trim()?.takeIf { it.isNotEmpty() }
        var changed = false
        state.update { current ->
            when {
                token == null && !current.githubAuthenticated -> {
                    current
                }

                token == null -> {
                    changed = true
                    current.copy(githubAuthenticated = false, githubTokenSecret = null)
                }

                current.githubAuthenticated && current.githubTokenSecret == token -> {
                    current
                }

                else -> {
                    changed = true
                    current.copy(
                        githubAuthenticated = true,
                        githubGeneration = current.githubGeneration + 1L,
                        githubTokenSecret = token,
                    )
                }
            }
        }
        if (changed) _changeGeneration.update { it + 1L }
    }

    internal fun applyForgejoTokens(tokens: List<HostToken>) {
        val activeByHost =
            tokens
                .mapNotNull { entry ->
                    val token = entry.token.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    HostNames.normalize(entry.host) to token
                }.toMap()

        var changed = false
        state.update { current ->
            val updated = current.forgejoHosts.toMutableMap()
            val allHosts = current.forgejoHosts.keys + activeByHost.keys
            for (host in allHosts) {
                val nextToken = activeByHost[host]
                val prev = current.forgejoHosts[host]
                when {
                    nextToken == null && (prev == null || !prev.authenticated) -> {}

                    nextToken == null -> {
                        changed = true
                        updated[host] = prev!!.copy(authenticated = false, tokenSecret = null)
                    }

                    prev != null && prev.authenticated && prev.tokenSecret == nextToken -> {}

                    else -> {
                        changed = true
                        val nextGen = (prev?.generation ?: 0L) + 1L
                        updated[host] = HostGeneration(authenticated = true, generation = nextGen, tokenSecret = nextToken)
                    }
                }
            }
            if (changed) current.copy(forgejoHosts = updated.toMap()) else current
        }
        if (changed) _changeGeneration.update { it + 1L }
    }

    private fun initialState(): TrackerState {
        val initialGithub =
            tokenStore
                .blockingCurrentToken()
                ?.accessToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return if (initialGithub != null) {
            TrackerState(
                githubAuthenticated = true,
                githubGeneration = 1L,
                githubTokenSecret = initialGithub,
            )
        } else {
            TrackerState()
        }
    }

    private data class TrackerState(
        val githubAuthenticated: Boolean = false,
        val githubGeneration: Long = 0L,
        val githubTokenSecret: String? = null,
        val forgejoHosts: Map<String, HostGeneration> = emptyMap(),
    )

    private data class HostGeneration(
        val authenticated: Boolean,
        val generation: Long,
        val tokenSecret: String?,
    )
}
