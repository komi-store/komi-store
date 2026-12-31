package zed.rainxch.core.data.repository

import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.local.db.DatabaseTestFixtures
import zed.rainxch.core.data.local.db.entities.StarredRepositoryEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class StarredRepositoryStreamingTest {
    @Test
    fun first_page_persists_base_rows_without_waiting_for_validation_and_reuses_unchanged_cache() =
        runBlocking {
            val releaseGate = CompletableDeferred<Unit>()
            val harness = Harness(token = "gho_token")
            try {
                harness.github.pages = { _, page ->
                    if (page != 1) {
                        emptyList()
                    } else {
                        listOf(
                            RepoFixture(1L, "cached", updatedAt = "2020-01-01T00:00:00Z"),
                            RepoFixture(2L, "fresh", updatedAt = "2020-01-01T00:00:00Z"),
                            RepoFixture(3L, "changed", updatedAt = "2030-01-01T00:00:00Z"),
                        )
                    }
                }
                harness.github.releases = {
                    releaseGate.await()
                    ReleaseFixture("v9", "app.apk")
                }
                harness.backend.releases = { null }
                harness.db.starredReposDao.insertStarred(
                    entity(
                        id = 1L,
                        latestVersion = "v1",
                        latestReleaseUrl = "https://github.com/acme/cached/releases/tag/v1",
                        lastSyncedAt = 2_000_000_000_000L,
                    ),
                )
                harness.db.starredReposDao.insertStarred(
                    entity(
                        id = 3L,
                        latestVersion = "v3",
                        latestReleaseUrl = "https://github.com/acme/changed/releases/tag/v3",
                        lastSyncedAt = 1_000L,
                    ),
                )

                val page = withTimeout(2_000L) { harness.repository.syncStarredPage(1, forceRefresh = true) }.getOrThrow()

                assertEquals(3, page.repositories.size)
                assertFalse(page.hasMore)
                val beforeValidation =
                    harness.repository
                        .getAllStarred()
                        .first()
                        .associateBy { it.repoId }
                assertEquals(3, beforeValidation.size)
                assertEquals("v1", beforeValidation.getValue(1L).latestVersion)
                assertEquals("v3", beforeValidation.getValue(3L).latestVersion)
                assertNull(beforeValidation.getValue(2L).latestVersion)

                releaseGate.complete(Unit)
                harness.repository.awaitReleaseValidation()

                val afterValidation =
                    harness.repository
                        .getAllStarred()
                        .first()
                        .associateBy { it.repoId }
                assertEquals("v9", afterValidation.getValue(1L).latestVersion)
                assertEquals("v9", afterValidation.getValue(2L).latestVersion)
                assertEquals("v9", afterValidation.getValue(3L).latestVersion)
                assertEquals(3, harness.github.releaseCalls.get(), "repo.updated_at does not change on release publish; validate all rows")
                assertEquals(
                    3,
                    harness.backend.requests.count {
                        it.path.endsWith("/releases/acme/cached") ||
                            it.path.endsWith("/releases/acme/fresh") ||
                            it.path.endsWith("/releases/acme/changed")
                    },
                )
            } finally {
                harness.close()
            }
        }

    @Test
    fun later_pages_are_only_fetched_on_demand_while_page_one_is_persisted_immediately() =
        runBlocking {
            val harness = Harness()
            try {
                harness.github.pages = { _, page ->
                    when (page) {
                        1 -> (1..50).map { RepoFixture(100L + it, "repo$it") }
                        2 -> listOf(RepoFixture(200L, "last"))
                        else -> emptyList()
                    }
                }
                harness.backend.releases = { null }

                val pageOne = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                assertEquals(50, pageOne.repositories.size)
                assertTrue(pageOne.hasMore)
                val emitted = withTimeout(2_000L) { harness.repository.getAllStarred().first { it.size == 50 } }
                assertEquals(50, emitted.size)
                assertEquals(1, harness.github.pageRequests(1))
                assertEquals(0, harness.github.pageRequests(2))

                harness.repository.awaitReleaseValidation()

                val pageTwo = harness.repository.syncStarredPage(2).getOrThrow()
                assertEquals(1, pageTwo.repositories.size)
                assertFalse(pageTwo.hasMore)
                assertEquals(1, harness.github.pageRequests(2))
                assertEquals(
                    51,
                    harness.repository
                        .getAllStarred()
                        .first()
                        .size,
                )
                harness.repository.awaitReleaseValidation()
            } finally {
                harness.close()
            }
        }

    @Test
    fun streaming_prunes_cancelled_stars_only_when_the_last_page_is_reached() =
        runBlocking {
            val harness = Harness()
            try {
                harness.github.pages = { _, page ->
                    when (page) {
                        1 -> (1..50).map { RepoFixture(100L + it, "first$it") }
                        2 -> listOf(RepoFixture(200L, "last"))
                        else -> emptyList()
                    }
                }
                harness.backend.releases = { null }
                harness.db.starredReposDao.insertStarred(entity(id = 999L, lastSyncedAt = 1L))

                val pageOne = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                assertTrue(pageOne.hasMore)
                assertTrue(
                    harness.repository
                        .getAllStarred()
                        .first()
                        .any { it.repoId == 999L },
                    "a partial round must not drop rows that may belong to later pages",
                )

                val pageTwo = harness.repository.syncStarredPage(2).getOrThrow()
                assertFalse(pageTwo.hasMore)
                val afterLastPage = harness.repository.getAllStarred().first()
                assertEquals(51, afterLastPage.size)
                assertTrue(afterLastPage.none { it.repoId == 999L })

                harness.db.starredReposDao.insertStarred(entity(id = 1000L, lastSyncedAt = 1L))
                harness.github.pages = { _, _ -> listOf(RepoFixture(300L, "fresh")) }
                val refreshed = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                assertFalse(refreshed.hasMore)
                val afterRefresh = harness.repository.getAllStarred().first()
                assertEquals(listOf(300L), afterRefresh.map { it.repoId })
                harness.repository.awaitReleaseValidation()
            } finally {
                harness.close()
            }
        }

    @Test
    fun a_failed_background_page_is_fetched_again_on_the_next_visit() =
        runBlocking {
            val harness = Harness()
            try {
                harness.github.pages = { _, page ->
                    when (page) {
                        1 -> (1..50).map { RepoFixture(100L + it, "first$it") }
                        2 -> listOf(RepoFixture(200L, "last"))
                        else -> emptyList()
                    }
                }
                harness.backend.releases = { null }
                harness.db.starredReposDao.insertStarred(
                    entity(id = 999L, lastSyncedAt = System.currentTimeMillis()),
                )
                assertTrue(harness.repository.needsSync(), "fresh rows alone do not prove a complete sync")

                assertTrue(
                    harness.repository
                        .syncStarredPage(1, forceRefresh = true)
                        .getOrThrow()
                        .hasMore,
                )
                harness.github.pageStatus = HttpStatusCode.NotFound
                harness.repository.startBackgroundFullSync()
                withTimeout(5_000L) {
                    while (harness.github.pageRequests(2) == 0) delay(10L)
                }
                assertFalse(harness.repository.needsSync(), "the unfinished round goes on where it stopped")

                harness.github.pageStatus = null
                withTimeout(5_000L) {
                    while (999L in harness.storedIds()) {
                        harness.repository.startBackgroundFullSync()
                        delay(10L)
                    }
                }
                assertEquals(51, harness.storedIds().size)
                assertEquals(1, harness.github.pageRequests(1))
                withTimeout(5_000L) {
                    while (harness.repository.needsSync()) delay(10L)
                }
                harness.repository.awaitReleaseValidation()
            } finally {
                harness.close()
            }
        }

    @Test
    fun loading_a_page_by_hand_does_not_stop_the_background_round() =
        runBlocking {
            val harness = Harness()
            try {
                harness.github.pages = { _, page ->
                    when (page) {
                        1 -> (1..50).map { RepoFixture(100L + it, "first$it") }
                        2 -> (1..50).map { RepoFixture(200L + it, "second$it") }
                        3 -> listOf(RepoFixture(300L, "last"))
                        else -> emptyList()
                    }
                }
                harness.backend.releases = { null }
                harness.db.starredReposDao.insertStarred(entity(id = 999L, lastSyncedAt = 1L))

                val _ = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                val _ = harness.repository.syncStarredPage(3).getOrThrow()
                assertTrue(999L in harness.storedIds(), "page 2 is still missing, so nothing may be removed yet")

                harness.repository.startBackgroundFullSync()
                withTimeout(5_000L) {
                    while (999L in harness.storedIds()) delay(10L)
                }
                assertEquals(101, harness.storedIds().size)
                harness.repository.awaitReleaseValidation()
            } finally {
                harness.close()
            }
        }

    @Test
    fun another_account_does_not_go_on_with_the_stars_of_the_previous_one() =
        runBlocking {
            val harness = Harness(token = "gho_first")
            try {
                harness.github.pages = { _, page ->
                    if (page == 1) (1..50).map { RepoFixture(100L + it, "first$it") } else emptyList()
                }
                harness.backend.releases = { null }
                val _ = harness.repository.syncStarredPage(1).getOrThrow()
                assertFalse(harness.repository.needsSync(), "the same account goes on where it stopped")

                harness.tokenStore.setToken("gho_second")
                assertTrue(harness.repository.needsSync())
                assertEquals(emptySet(), harness.storedIds())

                harness.github.pages = { _, _ -> listOf(RepoFixture(300L, "second")) }
                val _ = harness.repository.syncStarredPage(1).getOrThrow()
                assertEquals(setOf(300L), harness.storedIds())
                assertFalse(harness.repository.needsSync())
                harness.repository.awaitReleaseValidation()
            } finally {
                harness.close()
            }
        }

    @Test
    fun stars_lost_with_the_database_are_loaded_again_but_an_empty_list_is_not() =
        runBlocking {
            val root = Files.createTempDirectory("komi-starred").toFile()
            val ksafe = KSafe(fileName = "starred_prefs", baseDir = root)

            suspend fun afterRestartWithEmptyDatabase(block: suspend (Harness) -> Unit) {
                val harness = Harness(ksafe = ksafe)
                try {
                    harness.backend.releases = { null }
                    block(harness)
                    harness.repository.awaitReleaseValidation()
                } finally {
                    harness.close()
                }
            }
            try {
                afterRestartWithEmptyDatabase { harness ->
                    harness.github.pages = { _, _ -> listOf(RepoFixture(300L, "star")) }
                    val _ = harness.repository.syncStarredPage(1).getOrThrow()
                    assertFalse(harness.repository.needsSync())
                }
                afterRestartWithEmptyDatabase { harness ->
                    assertTrue(harness.repository.needsSync(), "the last sync found a star that is gone")
                    val _ = harness.repository.syncStarredPage(1).getOrThrow()
                    assertFalse(harness.repository.needsSync(), "this sync found no stars")
                }
                afterRestartWithEmptyDatabase { harness ->
                    assertFalse(harness.repository.needsSync(), "a user without stars is not asked for again")
                }
            } finally {
                ksafe.close()
                val _ = root.deleteRecursively()
            }
        }

    @Test
    fun user_initiated_is_only_true_for_force_refresh_page_one_and_validation_is_background() =
        runBlocking {
            val gateway = RecordingGateway()
            val harness = Harness(gateway = gateway)
            try {
                harness.github.pages = { _, page -> listOf(RepoFixture(300L + page, "page$page")) }
                harness.backend.releases = { null }

                val _ = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                val _ = harness.repository.syncStarredPage(2, forceRefresh = true).getOrThrow()
                val _ = harness.repository.syncStarredPage(3, forceRefresh = false).getOrThrow()
                harness.repository.awaitReleaseValidation()

                val syncContexts =
                    gateway.admitted
                        .filter { it.second.operationId.startsWith("starred-sync:") }
                        .associateBy { it.second.operationId }
                assertTrue(syncContexts.getValue("starred-sync:1").second.userInitiated)
                assertFalse(syncContexts.getValue("starred-sync:2").second.userInitiated)
                assertFalse(syncContexts.getValue("starred-sync:3").second.userInitiated)
                assertTrue(syncContexts.getValue("starred-sync:1").second.demand == TaskDemand.NormalProgress)
                assertTrue(syncContexts.getValue("starred-sync:2").second.demand == TaskDemand.NormalProgress)

                val validationContexts =
                    gateway.admitted.filter { it.second.operationId.startsWith("starred-rel") }
                assertTrue(validationContexts.isNotEmpty())
                assertTrue(
                    validationContexts.all {
                        !it.second.userInitiated && it.second.demand == TaskDemand.SpareCapacityOnly
                    },
                )
            } finally {
                harness.close()
            }
        }

    @Test
    fun signed_in_backend_404_falls_back_to_github_with_next_hop_flag() =
        runBlocking {
            val gateway = RecordingGateway()
            val harness = Harness(token = "gho_token", gateway = gateway)
            try {
                harness.github.pages = { _, _ -> listOf(RepoFixture(400L, "rel")) }
                harness.github.releases = { ReleaseFixture("v2", "app.apk") }
                harness.backend.releases = { null }

                val page = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                assertEquals(1, page.repositories.size)
                harness.repository.awaitReleaseValidation()

                val row =
                    harness.repository
                        .getAllStarred()
                        .first()
                        .single { it.repoId == 400L }
                assertEquals(
                    listOf("starred-sync:1", "starred-rel:acme/rel", "starred-rel-gh:acme/rel"),
                    gateway.admitted.map { it.second.operationId },
                    "backend 404 with signed-in state must request the GitHub fallback",
                )
                assertEquals(1, harness.github.releaseCalls.get(), "GitHub fallback should be attempted")
                assertEquals("v2", row.latestVersion)
                assertEquals("https://github.com/acme/rel/releases/tag/v2", row.latestReleaseUrl)
                assertEquals(1, harness.github.releaseCalls.get())

                val context = gateway.admitted.first { it.second.operationId == "starred-rel:acme/rel" }.second
                assertTrue(context.hasNextHop)
                assertEquals(TaskDemand.SpareCapacityOnly, context.demand)
                assertFalse(context.userInitiated)
            } finally {
                harness.close()
            }
        }

    @Test
    fun github_401_and_404_page_responses_report_terminal_signals_not_hard_fail() =
        runBlocking {
            val cases =
                listOf(
                    HttpStatusCode.Unauthorized to AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                    HttpStatusCode.NotFound to AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                )
            for ((status, expectedSignal) in cases) {
                val gateway = RecordingGateway()
                val harness = Harness(token = "gho_token", gateway = gateway)
                try {
                    harness.github.pageStatus = status
                    val result = harness.repository.syncStarredPage(1, forceRefresh = true)
                    assertTrue(result.isFailure, "HTTP ${status.value} must fail the page fetch")
                    val signals = gateway.signals.filter { it.first == "starred-sync:1" }
                    assertTrue(
                        signals.any { it.second == expectedSignal },
                        "HTTP ${status.value} must settle as $expectedSignal, got $signals",
                    )
                    assertTrue(
                        signals.none { it.second is AdapterSignal.HardFail },
                        "HTTP ${status.value} must not be classified as HardFail: $signals",
                    )
                } finally {
                    harness.close()
                }
            }
        }

    @Test
    fun signed_out_backend_404_does_not_fall_back_to_github() =
        runBlocking {
            val gateway = RecordingGateway()
            val harness = Harness(token = null, gateway = gateway)
            try {
                harness.github.pages = { _, _ -> listOf(RepoFixture(410L, "rel")) }
                harness.github.releases = { ReleaseFixture("v2", "app.apk") }
                harness.backend.releases = { null }

                val page = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                assertEquals(1, page.repositories.size)
                harness.repository.awaitReleaseValidation()

                val row =
                    harness.repository
                        .getAllStarred()
                        .first()
                        .single { it.repoId == 410L }
                assertNull(row.latestVersion)
                assertEquals(0, harness.github.releaseCalls.get())
                assertEquals(1, harness.backend.requests.size)
                val context = gateway.admitted.first { it.second.operationId == "starred-rel:acme/rel" }.second
                assertFalse(context.hasNextHop)
            } finally {
                harness.close()
            }
        }

    @Test
    fun only_a_finished_check_marks_a_star_as_having_nothing_to_install() =
        runBlocking {
            val harness = Harness(token = null)
            try {
                harness.github.pages = { _, _ -> listOf(RepoFixture(420L, "library"), RepoFixture(421L, "unreachable")) }
                harness.backend.releases = { request ->
                    if (request.path.endsWith("/library")) ReleaseFixture("v1", "sources.tar.gz") else null
                }

                repeat(2) {
                    val _ = harness.repository.syncStarredPage(1, forceRefresh = true).getOrThrow()
                    harness.repository.awaitReleaseValidation()

                    val rows =
                        harness.repository
                            .getAllStarred()
                            .first()
                            .associateBy { it.repoId }
                    assertTrue(rows.getValue(420L).isReleaseChecked)
                    assertNull(rows.getValue(420L).latestVersion)
                    assertNull(rows.getValue(420L).latestReleaseUrl)
                    assertFalse(rows.getValue(421L).isReleaseChecked)
                }
            } finally {
                harness.close()
            }
        }

    @Test
    fun auth_required_during_validation_stops_the_remaining_batch() =
        runBlocking {
            val gateway =
                RecordingGateway(
                    gatewayConfig = NetworkGatewayConfig(globalMaxConcurrent = 1),
                    deny = { context ->
                        if (context.operationId.startsWith("starred-rel")) {
                            NetworkGateway.Admission.FailFast(
                                code = FailureCode.AuthRequired,
                                reason = "test auth required",
                            )
                        } else {
                            null
                        }
                    },
                )
            val harness = Harness(token = "gho_token", gateway = gateway)
            try {
                harness.github.pages = { _, _ ->
                    listOf(
                        RepoFixture(500L, "a"),
                        RepoFixture(501L, "b"),
                        RepoFixture(502L, "c"),
                    )
                }
                harness.backend.releases = { null }

                val page = harness.repository.syncStarredPage(1).getOrThrow()
                assertEquals(3, page.repositories.size)
                harness.repository.awaitReleaseValidation()

                val releaseAdmissions =
                    gateway.admitted.count { it.second.operationId.startsWith("starred-rel") }
                assertEquals(1, releaseAdmissions, "the first AuthRequired must cancel the rest of the batch")
                assertTrue(harness.backend.requests.isEmpty())
                assertTrue(harness.github.requests.none { it.path.endsWith("/releases") })
                assertTrue(
                    harness.repository
                        .getAllStarred()
                        .first()
                        .all { it.latestVersion == null },
                )
            } finally {
                harness.close()
            }
        }

    @Test
    fun legacy_sync_starred_repos_pages_through_everything_respects_freshness_and_prunes() =
        runBlocking {
            val gateway = RecordingGateway()
            val harness = Harness(gateway = gateway)
            try {
                harness.github.pages = { _, page ->
                    when (page) {
                        1 -> (1..50).map { RepoFixture(600L + it, "legacy$it") }
                        2 -> listOf(RepoFixture(700L, "last"))
                        else -> emptyList()
                    }
                }
                harness.backend.releases = { null }

                assertTrue(harness.repository.syncStarredRepos(forceRefresh = false).isSuccess)
                harness.repository.awaitReleaseValidation()
                assertEquals(
                    51,
                    harness.repository
                        .getAllStarred()
                        .first()
                        .size,
                )
                assertEquals(1, harness.github.pageRequests(1))
                assertEquals(1, harness.github.pageRequests(2))
                val firstSyncContexts =
                    gateway.admitted
                        .filter { it.second.operationId.startsWith("starred-sync:") }
                        .map { it.second.operationId to it.second.userInitiated }
                assertEquals(
                    listOf("starred-sync:1" to false, "starred-sync:2" to false),
                    firstSyncContexts,
                )

                harness.db.starredReposDao.insertStarred(entity(id = 999L, lastSyncedAt = 1L))
                assertTrue(harness.repository.syncStarredRepos(forceRefresh = false).isSuccess)
                assertEquals(1, harness.github.pageRequests(1), "a fresh cache must skip the full sync")
                assertEquals(
                    52,
                    harness.repository
                        .getAllStarred()
                        .first()
                        .size,
                )

                assertTrue(harness.repository.syncStarredRepos(forceRefresh = true).isSuccess)
                harness.repository.awaitReleaseValidation()
                assertEquals(2, harness.github.pageRequests(1))
                assertEquals(2, harness.github.pageRequests(2))
                assertEquals(
                    51,
                    harness.repository
                        .getAllStarred()
                        .first()
                        .size,
                )
                val pageContextsAfterRefresh =
                    gateway.admitted
                        .filter { it.second.operationId.startsWith("starred-sync:") }
                        .takeLast(2)
                        .map { it.second.operationId to it.second.userInitiated }
                assertEquals(
                    listOf("starred-sync:1" to true, "starred-sync:2" to false),
                    pageContextsAfterRefresh,
                )
            } finally {
                harness.close()
            }
        }

    @Test
    fun username_import_requires_sign_in_and_marks_stars_without_an_app_or_a_finished_check() =
        runBlocking {
            val signedOutHarness = Harness(token = null)
            try {
                val denied = signedOutHarness.repository.fetchStarredPageByCursorForUsername("alice", null, 1)
                assertTrue(denied.isFailure, "GraphQL user star import requires a signed-in account")
            } finally {
                signedOutHarness.close()
            }

            val gateway = RecordingGateway()
            val harness = Harness(token = "gho_token", gateway = gateway)
            try {
                harness.github.graphqlPages = { cursor ->
                    when (cursor) {
                        null -> {
                            """
                            {
                              "data": {
                                "user": {
                                  "starredRepositories": {
                                    "totalCount": 3,
                                    "pageInfo": { "hasNextPage": true, "endCursor": "CUR_1" },
                                    "edges": [
                                      {
                                        "starredAt": "2026-01-01T00:00:00Z",
                                        "node": {
                                          "databaseId": 801,
                                          "name": "android-app",
                                          "owner": { "login": "acme", "avatarUrl": "https://example.com/a.png" },
                                          "description": "apk app",
                                          "primaryLanguage": { "name": "Kotlin" },
                                          "url": "https://github.com/acme/android-app",
                                          "stargazerCount": 12,
                                          "forkCount": 1,
                                          "issues": { "totalCount": 0 },
                                          "latestRelease": {
                                            "tagName": "v1.0.0",
                                            "url": "https://github.com/acme/android-app/releases/tag/v1.0.0",
                                            "isDraft": false,
                                            "isPrerelease": false,
                                            "releaseAssets": { "nodes": [ { "name": "app-release.apk" } ] }
                                          }
                                        }
                                      },
                                      {
                                        "starredAt": "2026-01-02T00:00:00Z",
                                        "node": {
                                          "databaseId": 802,
                                          "name": "library-only",
                                          "owner": { "login": "acme", "avatarUrl": "https://example.com/a.png" },
                                          "description": "no installers",
                                          "primaryLanguage": { "name": "Kotlin" },
                                          "url": "https://github.com/acme/library-only",
                                          "stargazerCount": 99,
                                          "forkCount": 3,
                                          "issues": { "totalCount": 0 },
                                          "latestRelease": {
                                            "tagName": "v1.0.0",
                                            "url": "https://github.com/acme/library-only/releases/tag/v1.0.0",
                                            "isDraft": false,
                                            "isPrerelease": false,
                                            "releaseAssets": { "nodes": [ { "name": "lib-1.0.0.src.rpm" } ] }
                                          }
                                        }
                                      }
                                    ]
                                  }
                                }
                              }
                            }
                            """.trimIndent()
                        }

                        "CUR_1" -> {
                            """
                            {
                              "data": {
                                "user": {
                                  "starredRepositories": {
                                    "totalCount": 3,
                                    "pageInfo": { "hasNextPage": false, "endCursor": "CUR_2" },
                                    "edges": [
                                      {
                                        "starredAt": "2026-01-03T00:00:00Z",
                                        "node": {
                                          "databaseId": 803,
                                          "name": "msix-app",
                                          "owner": { "login": "acme", "avatarUrl": "https://example.com/a.png" },
                                          "description": "windows msix",
                                          "primaryLanguage": { "name": "C#" },
                                          "url": "https://github.com/acme/msix-app",
                                          "stargazerCount": 20,
                                          "forkCount": 2,
                                          "issues": { "totalCount": 0 },
                                          "latestRelease": {
                                            "tagName": "v2.0.0",
                                            "url": "https://github.com/acme/msix-app/releases/tag/v2.0.0",
                                            "isDraft": false,
                                            "isPrerelease": false,
                                            "releaseAssets": { "nodes": [ { "name": "installer.msixbundle" } ] }
                                          }
                                        }
                                      },
                                      {
                                        "starredAt": "2026-01-04T00:00:00Z",
                                        "node": {
                                          "databaseId": 804,
                                          "name": "rate-limited-node",
                                          "owner": { "login": "acme", "avatarUrl": "https://example.com/a.png" },
                                          "description": "partial graphql error",
                                          "primaryLanguage": { "name": "Rust" },
                                          "url": "https://github.com/acme/rate-limited-node",
                                          "stargazerCount": 5,
                                          "forkCount": 0,
                                          "issues": { "totalCount": 0 },
                                          "latestRelease": null
                                        }
                                      }
                                    ]
                                  }
                                }
                              },
                              "errors": [ { "type": "RATE_LIMITED", "message": "API rate limit exceeded" } ]
                            }
                            """.trimIndent()
                        }

                        else -> {
                            """{"data":{"user":{"starredRepositories":{"totalCount":0,""" +
                                """"pageInfo":{"hasNextPage":false,"endCursor":null},"edges":[]}}}}"""
                        }
                    }
                }

                val pageOne = harness.repository.fetchStarredPageByCursorForUsername(" @alice ", null, 1).getOrThrow()
                assertEquals(listOf(801L, 802L), pageOne.repositories.map { it.repoId })
                assertEquals(
                    listOf("v1.0.0", null),
                    pageOne.repositories.map { it.latestVersion },
                    "a repo with only .src.rpm has no app",
                )
                assertTrue(pageOne.repositories.all { it.isReleaseChecked })
                assertEquals(2, pageOne.scannedCount)
                assertEquals(3, pageOne.totalCount)
                assertTrue(pageOne.hasMore)
                assertEquals("CUR_1", pageOne.nextCursor)
                assertFalse(pageOne.rateLimited)

                val pageTwo = harness.repository.fetchStarredPageByCursorForUsername("alice", pageOne.nextCursor, 2).getOrThrow()
                assertEquals(listOf(803L, 804L), pageTwo.repositories.map { it.repoId })
                assertEquals(
                    listOf("v2.0.0", null),
                    pageTwo.repositories.map { it.latestVersion },
                    "MSIX bundles count as installable apps",
                )
                assertEquals(listOf(true, false), pageTwo.repositories.map { it.isReleaseChecked })
                assertEquals(1, pageTwo.uncheckedCount, "HTTP 200 GraphQL rate-limit error marks null release as unchecked")
                assertTrue(pageTwo.rateLimited)
                assertFalse(pageTwo.hasMore)
                assertEquals(
                    0,
                    harness.repository
                        .getAllStarred()
                        .first()
                        .size,
                )
                assertEquals(0, harness.github.releaseCalls.get())
                assertTrue(harness.backend.requests.isEmpty())

                val empty = harness.repository.fetchStarredForUsername("  ")
                assertTrue(empty.isFailure)
            } finally {
                harness.close()
            }
        }

    private fun entity(
        id: Long,
        latestVersion: String? = null,
        latestReleaseUrl: String? = null,
        lastSyncedAt: Long = 0L,
    ) = StarredRepositoryEntity(
        repoId = id,
        repoName = "repo$id",
        repoOwner = "acme",
        repoOwnerAvatarUrl = "https://example.com/avatar.png",
        repoDescription = "desc",
        primaryLanguage = "Kotlin",
        repoUrl = "https://github.com/acme/repo$id",
        stargazersCount = 1,
        forksCount = 0,
        openIssuesCount = 0,
        latestVersion = latestVersion,
        latestReleaseUrl = latestReleaseUrl,
        starredAt = 1_000L,
        addedAt = 1_000L,
        lastSyncedAt = lastSyncedAt,
    )
}

private class Harness(
    token: String? = null,
    gateway: RecordingGateway = RecordingGateway(),
    ksafe: KSafe? = null,
) : AutoCloseable {
    val db = DatabaseTestFixtures.inMemoryDatabase()
    val tokenStore = FakeTokenStore(token)
    val github = GitHubMock()
    val backend = BackendMock(tokenStore)
    private val validationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val repository =
        StarredRepositoryImpl(
            starredRepoDao = db.starredReposDao,
            installedAppsDao = db.installedAppDao,
            platform = Platform.ANDROID,
            clientProvider = null,
            backendApiClient = backend.client,
            gateway = gateway,
            tokenStore = tokenStore,
            httpClientOverride = github.client,
            validationScope = validationScope,
            ksafe = ksafe,
        )

    suspend fun storedIds(): Set<Long> =
        repository
            .getAllStarred()
            .first()
            .map { it.repoId }
            .toSet()

    override fun close() {
        validationScope.cancel()
        github.client.close()
        backend.close()
        db.close()
    }
}

private data class RecordedRequest(
    val path: String,
    val page: Int?,
    val perPage: Int?,
    val accept: String?,
)

private fun record(request: HttpRequestData): RecordedRequest =
    RecordedRequest(
        path = request.url.encodedPath,
        page = request.url.parameters["page"]?.toIntOrNull(),
        perPage = request.url.parameters["per_page"]?.toIntOrNull(),
        accept = request.headers[HttpHeaders.Accept],
    )

private class GitHubMock {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val releaseCalls = AtomicInteger(0)
    var pages: suspend (String, Int) -> List<RepoFixture> = { _, _ -> emptyList() }
    var releases: suspend (RecordedRequest) -> ReleaseFixture? = { null }
    var graphqlPages: suspend (String?) -> String = {
        """{"data":{"user":{"starredRepositories":{"totalCount":0,""" +
            """"pageInfo":{"hasNextPage":false,"endCursor":null},"edges":[]}}}}"""
    }
    var pageStatus: HttpStatusCode? = null

    val client =
        HttpClient(
            MockEngine { request ->
                val recorded = record(request)
                requests += recorded
                when {
                    recorded.path == "/graphql" -> {
                        val bodyText = (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
                        val cursor = Regex(""""cursor"\s*:\s*"([^"]+)"""").find(bodyText)?.groupValues?.get(1)
                        respond(
                            content = graphqlPages(cursor),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }

                    recorded.path == "/user/starred" -> {
                        val errorStatus = pageStatus
                        if (errorStatus != null) {
                            respond("", errorStatus)
                        } else {
                            respond(
                                content = pageJson(pages(recorded.path, recorded.page ?: 1)),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }

                    recorded.path.startsWith("/users/") && recorded.path.endsWith("/starred") -> {
                        respond(
                            content = pageJson(pages(recorded.path, recorded.page ?: 1)),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }

                    recorded.path.endsWith("/releases") -> {
                        releaseCalls.incrementAndGet()
                        val release = releases(recorded)
                        if (release == null) {
                            respond("", HttpStatusCode.NotFound)
                        } else {
                            respond(
                                content = release.json(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }

                    else -> {
                        respond("", HttpStatusCode.NotFound)
                    }
                }
            },
        ) {
            install(ContentNegotiation) {
                json(gitHubJson)
            }
            defaultRequest {
                url("https://api.github.com")
            }
            expectSuccess = false
        }

    fun pageRequests(page: Int): Int = requests.count { it.path == "/user/starred" && it.page == page }

    fun userPageRequests(page: Int): Int =
        requests.count { it.path.startsWith("/users/") && it.path.endsWith("/starred") && it.page == page }
}

private class BackendMock(
    tokenStore: TokenStore,
) : AutoCloseable {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    var releases: suspend (RecordedRequest) -> ReleaseFixture? = { null }

    val client =
        BackendApiClient(
            proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
            tokenStore = tokenStore,
            clientFactory = {
                HttpClient(
                    MockEngine { request ->
                        val recorded = record(request)
                        requests += recorded
                        val release = releases(recorded)
                        if (release == null) {
                            respond("", HttpStatusCode.NotFound)
                        } else {
                            respond(
                                content = release.json(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                )
            },
        )

    override fun close() {
        client.close()
    }
}

private data class RepoFixture(
    val id: Long,
    val name: String = "repo$id",
    val starredAt: String? = "2026-01-01T00:00:00Z",
    val updatedAt: String? = "2020-01-01T00:00:00Z",
)

private fun RepoFixture.json(): String =
    buildString {
        append("{")
        append("\"id\":$id,")
        append("\"name\":\"$name\",")
        append("\"owner\":{\"login\":\"acme\",\"avatar_url\":\"https://example.com/avatar.png\"},")
        append("\"description\":\"desc\",\"language\":\"Kotlin\",")
        append("\"html_url\":\"https://github.com/acme/$name\",")
        append("\"stargazers_count\":10,\"forks_count\":2,\"open_issues_count\":1")
        if (updatedAt != null) {
            append(",\"updated_at\":\"$updatedAt\"")
        }
        append("}")
    }

private fun pageJson(repos: List<RepoFixture>): String =
    repos.joinToString(prefix = "[", postfix = "]", separator = ",") { repo ->
        if (repo.starredAt == null) {
            repo.json()
        } else {
            """{"starred_at":"${repo.starredAt}","repo":${repo.json()}}"""
        }
    }

private data class ReleaseFixture(
    val tag: String,
    val assetName: String,
)

private fun ReleaseFixture.json(): String =
    """
    [
      {
        "id": 1,
        "tag_name": "$tag",
        "name": "$tag",
        "draft": false,
        "prerelease": false,
        "tarball_url": "https://example.com/tarball",
        "zipball_url": "https://example.com/zipball",
        "html_url": "https://github.com/acme/rel/releases/tag/$tag",
        "assets": [
          {
            "id": 2,
            "name": "$assetName",
            "content_type": "application/vnd.android.package-archive",
            "size": 1024,
            "browser_download_url": "https://github.com/acme/rel/releases/download/$tag/$assetName"
          }
        ]
      }
    ]
    """.trimIndent()

private class RecordingGateway(
    private val gatewayConfig: NetworkGatewayConfig = NetworkGatewayConfig(globalMaxConcurrent = 4),
    private val deny: (zed.rainxch.core.data.scheduling.NetworkAttemptContext) -> NetworkGateway.Admission.FailFast? = { null },
) : NetworkGateway {
    override val config: NetworkGatewayConfig = gatewayConfig
    override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val statusFlow = MutableStateFlow(GatewayUiStatus())
    override val networkGeneration = 0L
    val admitted =
        CopyOnWriteArrayList<Pair<zed.rainxch.core.data.scheduling.NetworkEgress, zed.rainxch.core.data.scheduling.NetworkAttemptContext>>()
    val signals = CopyOnWriteArrayList<Pair<String?, AdapterSignal>>()
    private val nextLeaseId = AtomicLong(1L)

    override suspend fun admit(
        egress: zed.rainxch.core.data.scheduling.NetworkEgress,
        context: zed.rainxch.core.data.scheduling.NetworkAttemptContext,
    ): NetworkGateway.Admission {
        admitted += egress to context
        deny(context)?.let { return it }
        return NetworkGateway.Admission.Grant(NetworkGateway.Lease(nextLeaseId.getAndIncrement()))
    }

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: zed.rainxch.core.data.scheduling.NetworkEgress,
        signal: AdapterSignal,
        context: zed.rainxch.core.data.scheduling.NetworkAttemptContext?,
    ) {
        signals += context?.operationId to signal
    }

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
}
