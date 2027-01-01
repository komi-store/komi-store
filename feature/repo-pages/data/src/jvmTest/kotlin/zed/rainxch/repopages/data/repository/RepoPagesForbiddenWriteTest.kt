package zed.rainxch.repopages.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.ActionNotAllowedException
import kotlin.test.Test
import kotlin.test.assertIs

class RepoPagesForbiddenWriteTest {
    @Test
    fun a_write_that_github_forbids_fails_as_not_allowed_for_the_account() =
        runBlocking<Unit> {
            val client =
                HttpClient(MockEngine { respond("{}", HttpStatusCode.Forbidden) }) {
                    install(ContentNegotiation) { json() }
                }
            try {
                val repository = RepoPagesRepositoryImpl(GitHubClientProvider.fixed(client), SilentLogger)

                val failures =
                    listOf(
                        repository.addIssueComment("acme", "app", 1, "Hello"),
                        repository.createIssue("acme", "app", "Title", "Body"),
                        repository.reactToIssue("acme", "app", 1),
                        repository.reactToComment("acme", "app", 2L),
                    ).map { it.exceptionOrNull() }

                failures.forEach { assertIs<ActionNotAllowedException>(it) }
            } finally {
                client.close()
            }
        }

    private object SilentLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }
}
