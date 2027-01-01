package zed.rainxch.core.data.download

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.OFFLINE_PROXY
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallPolicy
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DigestSovereigntyRefetchTest {
    @Test
    fun refetch_outcome_uses_auth_bucket_and_detects_in_place_same_url_clobber(): Unit =
        runBlocking {
            val client =
                mockGithubClient {
                    respond(
                        content = clobberedReleaseJson(releaseId = 500L, assetId = 200L, digest = DIGEST_NEW),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            try {
                val gateway = RecordingGateway()
                val refetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { client },
                        logger = NoopLogger,
                        gateway = gateway,
                        tokenStore = FakeTokenStore(initialToken = "gho_authed_token"),
                    )

                val outcome = refetcher.refetchOutcome(sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD))

                val moved = assertIs<AssetRefetchOutcome.Moved>(outcome)
                assertEquals(200L, moved.spec.asset.id)
                assertEquals(DIGEST_NEW, moved.spec.asset.digest)
                assertEquals(500L, moved.spec.releaseId)
                assertEquals(1, gateway.admitted.size)
                assertTrue(
                    gateway.admitted
                        .single()
                        .credentialGroup
                        .contains("auth"),
                    "Signed-in refetch must route through authenticated credential group",
                )
            } finally {
                client.close()
            }
        }

    @Test
    fun refetch_outcome_uses_backend_fallback_only_on_strict_monotonic_advance_else_unverifiable(): Unit =
        runBlocking {
            val failingGithub =
                mockGithubClient {
                    respond(
                        content = """{"message":"Service Unavailable"}""",
                        status = HttpStatusCode.ServiceUnavailable,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val advancingBackend = mockBackendClient(releaseId = 500L, assetId = 200L, digest = DIGEST_NEW)
            val staleBackend = mockBackendClient(releaseId = 500L, assetId = 99L, digest = DIGEST_OLD)
            try {
                val spec = sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
                val movedRefetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { failingGithub },
                        logger = NoopLogger,
                        gateway = RecordingGateway(),
                        backendApiClient = advancingBackend,
                    )
                val moved = assertIs<AssetRefetchOutcome.Moved>(movedRefetcher.refetchOutcome(spec))
                assertEquals(200L, moved.spec.asset.id)
                assertEquals(DIGEST_NEW, moved.spec.asset.digest)

                val staleRefetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { failingGithub },
                        logger = NoopLogger,
                        gateway = RecordingGateway(),
                        backendApiClient = staleBackend,
                    )
                assertIs<AssetRefetchOutcome.Unverifiable>(staleRefetcher.refetchOutcome(spec))
            } finally {
                failingGithub.close()
                advancingBackend.close()
                staleBackend.close()
            }
        }

    @Test
    fun signed_out_refetch_takes_the_file_our_server_lists_for_the_same_release(): Unit =
        runBlocking {
            val github = mockGithubClient { error("signed out, GitHub must not be asked") }
            val backend = mockBackendClient(releaseId = 500L, assetId = 200L, digest = DIGEST_NEW)
            try {
                val known = sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
                val withoutId = sampleSpec(releaseId = 500L, assetId = 0L, digest = null)
                val refetcher = signedOutRefetcher(github, backend)

                for (spec in listOf(known, withoutId)) {
                    val moved = assertIs<AssetRefetchOutcome.Moved>(refetcher.refetchOutcome(spec))
                    assertEquals("v1.0.0", moved.spec.releaseTag)
                    assertEquals("app.apk", moved.spec.asset.name)
                    assertEquals(200L, moved.spec.asset.id)
                }
            } finally {
                github.close()
                backend.close()
            }
        }

    @Test
    fun signed_out_refetch_asks_for_sign_in_when_our_server_knows_no_newer_file(): Unit =
        runBlocking {
            val github = mockGithubClient { error("signed out, GitHub must not be asked") }
            val backend = mockBackendClient(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
            try {
                val sameFile = sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
                val newerFile = sampleSpec(releaseId = 500L, assetId = 150L, digest = DIGEST_NEW)
                val refetcher = signedOutRefetcher(github, backend)

                for (spec in listOf(sameFile, newerFile)) {
                    val outcome = assertIs<AssetRefetchOutcome.Unverifiable>(refetcher.refetchOutcome(spec))
                    assertEquals(FailureCode.AuthRequired, outcome.failureCode)
                }
            } finally {
                github.close()
                backend.close()
            }
        }

    @Test
    fun signed_out_refetch_does_not_ask_for_sign_in_when_the_release_lost_the_file(): Unit =
        runBlocking {
            val github = mockGithubClient { error("signed out, GitHub must not be asked") }
            val backend = mockBackendClient(releaseId = 500L, assetId = 200L, digest = DIGEST_NEW)
            try {
                val spec = sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
                val removed = spec.copy(asset = spec.asset.copy(name = "removed.apk"))

                assertEquals(AssetRefetchOutcome.Removed, signedOutRefetcher(github, backend).refetchOutcome(removed))
            } finally {
                github.close()
                backend.close()
            }
        }

    @Test
    fun refetch_tells_a_file_the_release_lost_from_one_that_did_not_change(): Unit =
        runBlocking {
            val github =
                mockGithubClient {
                    respond(
                        content = clobberedReleaseJson(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            try {
                val refetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { github },
                        logger = NoopLogger,
                        gateway = RecordingGateway(),
                        tokenStore = FakeTokenStore(initialToken = "gho_authed_token"),
                    )
                val listed = sampleSpec(releaseId = 500L, assetId = 100L, digest = DIGEST_OLD)
                val lost = listed.copy(asset = listed.asset.copy(name = "removed.apk"))
                val unknownRelease = lost.copy(releaseId = 1L, releaseTag = "v0.1.0")

                assertEquals(AssetRefetchOutcome.Unchanged, refetcher.refetchOutcome(listed))
                assertEquals(AssetRefetchOutcome.Removed, refetcher.refetchOutcome(lost))
                assertEquals(AssetRefetchOutcome.Unchanged, refetcher.refetchOutcome(unknownRelease))
            } finally {
                github.close()
            }
        }

    @Test
    fun auto_update_verify_handles_moved_zero_redownload_and_direct_clobber(): Unit =
        runBlocking {
            val dir = Files.createTempDirectory("komi-autoupdate-refetch").toFile()
            try {
                val movedSpec = sampleSpec(releaseId = 500L, assetId = 200L, digest = DIGEST_NEW)
                val verifier = exactTextDigestVerifier()

                val alreadyNew = File(dir, "already-new.apk").apply { writeText(DIGEST_NEW) }
                val zeroRedownloadCalls = AtomicInteger(0)
                val zeroRedownload =
                    AutoUpdateForegroundYieldPolicy.verifyDigestWithSourceRefetch(
                        appName = "ClobberApp",
                        filePath = alreadyNew.absolutePath,
                        expectedDigest = DIGEST_OLD,
                        usedMirror = false,
                        digestVerifier = verifier,
                        deleteFile = { File(it).delete() },
                        refetchOutcome = { AssetRefetchOutcome.Moved(movedSpec) },
                        directRefetch = {
                            zeroRedownloadCalls.incrementAndGet()
                            null
                        },
                    )
                assertEquals(alreadyNew.absolutePath, zeroRedownload.filePath)
                assertEquals(movedSpec, zeroRedownload.refreshedSpec)
                assertEquals(0, zeroRedownloadCalls.get())

                val raceOld = File(dir, "race-old.apk").apply { writeText("truncated-old") }
                val raceNew = File(dir, "race-new.apk")
                val raceCalls = AtomicInteger(0)
                val raceResult =
                    AutoUpdateForegroundYieldPolicy.verifyDigestWithSourceRefetch(
                        appName = "ClobberApp",
                        filePath = raceOld.absolutePath,
                        expectedDigest = DIGEST_OLD,
                        usedMirror = false,
                        digestVerifier = verifier,
                        deleteFile = { File(it).delete() },
                        refetchOutcome = { AssetRefetchOutcome.Moved(movedSpec) },
                        directRefetch = { spec ->
                            raceCalls.incrementAndGet()
                            assertEquals(200L, spec?.asset?.id)
                            raceNew.writeText(DIGEST_NEW)
                            raceNew.absolutePath
                        },
                    )
                assertFalse(raceOld.exists())
                assertEquals(1, raceCalls.get())
                assertEquals(raceNew.absolutePath, raceResult.filePath)
                assertEquals(movedSpec, raceResult.refreshedSpec)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun auto_update_verify_surfaces_unverifiable_error_instead_of_tampered(): Unit =
        runBlocking {
            val dir = Files.createTempDirectory("komi-autoupdate-unverifiable").toFile()
            try {
                val unverifiableFile = File(dir, "unverifiable.apk").apply { writeText("stale") }
                val error =
                    assertFailsWith<IllegalStateException> {
                        AutoUpdateForegroundYieldPolicy.verifyDigestWithSourceRefetch(
                            appName = "OfflineApp",
                            filePath = unverifiableFile.absolutePath,
                            expectedDigest = DIGEST_OLD,
                            usedMirror = false,
                            digestVerifier = exactTextDigestVerifier(),
                            deleteFile = { File(it).delete() },
                            refetchOutcome = { AssetRefetchOutcome.Unverifiable(FailureCode.CooldownActive) },
                            directRefetch = { null },
                        )
                    }
                assertFalse(unverifiableFile.exists())
                val message = assertNotNull(error.message)
                assertTrue(message.contains("Unable to verify latest release checksum"))
                assertTrue(message.contains(FailureCode.CooldownActive.wireName))
                assertFalse(message.contains("tampered"))
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun signedOutRefetcher(
        github: HttpClient,
        backend: BackendApiClient,
    ) = DefaultAssetSourceRefetcher(
        httpClient = { github },
        logger = NoopLogger,
        gateway = RecordingGateway(githubCredGroup = "github-core:anon"),
        backendApiClient = backend,
    )

    private fun mockBackendClient(
        releaseId: Long,
        assetId: Long,
        digest: String,
    ): BackendApiClient =
        BackendApiClient(
            proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
            tokenStore = FakeTokenStore(),
            clientFactory = {
                HttpClient(
                    MockEngine {
                        respond(
                            content = clobberedReleaseJson(releaseId = releaseId, assetId = assetId, digest = digest),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                )
            },
        )

    private fun exactTextDigestVerifier(): DigestVerifier =
        object : DigestVerifier {
            override suspend fun computeSha256(filePath: String): String? = null

            override suspend fun verify(
                filePath: String,
                expectedDigest: String,
            ): String? =
                if (File(filePath).readText() == expectedDigest) {
                    null
                } else {
                    "digest mismatch"
                }
        }

    @Test
    fun stream_digest_verifier_rejects_malformed_expected_digest_with_mismatch(): Unit =
        runBlocking {
            val dir = Files.createTempDirectory("komi-stream-digest").toFile()
            try {
                val payload = File(dir, "sample.apk").apply { writeText("hello-komi") }
                val actual = assertNotNull(StreamDigestVerifier.computeSha256(payload.absolutePath))

                assertNull(StreamDigestVerifier.verify(payload.absolutePath, actual))
                assertNotNull(StreamDigestVerifier.verify(payload.absolutePath, DIGEST_OLD))
                val malformed = StreamDigestVerifier.verify(payload.absolutePath, "sha256:abc")
                assertNotNull(malformed)
                assertTrue(malformed.contains("invalid expected digest"))
                assertNotNull(StreamDigestVerifier.verify(payload.absolutePath, "md5:1234"))
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun mockGithubClient(
        handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(
            io.ktor.client.request.HttpRequestData,
        ) -> io.ktor.client.request.HttpResponseData,
    ): HttpClient =
        HttpClient(MockEngine { request -> handler(request) }) {
            defaultRequest {
                url("https://api.github.com")
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

    private fun sampleSpec(
        releaseId: Long?,
        assetId: Long,
        digest: String?,
    ): DownloadSpec =
        DownloadSpec(
            packageName = "com.acme.app",
            repoOwner = "acme",
            repoName = "app",
            asset =
                GithubAsset(
                    id = assetId,
                    name = "app.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 1_024L,
                    downloadUrl = SAME_URL,
                    digest = digest,
                ),
            displayAppName = "Acme App",
            installPolicy = InstallPolicy.AlwaysInstall,
            releaseTag = "v1.0.0",
            releaseId = releaseId,
        )

    private fun clobberedReleaseJson(
        releaseId: Long,
        assetId: Long,
        digest: String,
    ): String =
        """
        [
          {
            "id": $releaseId,
            "tag_name": "v1.0.0",
            "name": "v1.0.0",
            "draft": false,
            "prerelease": false,
            "published_at": "2026-10-02T00:00:00Z",
            "created_at": "2026-10-01T00:00:00Z",
            "tarball_url": "https://api.github.com/repos/acme/app/tarball/v1.0.0",
            "zipball_url": "https://api.github.com/repos/acme/app/zipball/v1.0.0",
            "html_url": "https://github.com/acme/app/releases/tag/v1.0.0",
            "assets": [
              {
                "id": $assetId,
                "name": "app.apk",
                "content_type": "application/vnd.android.package-archive",
                "size": 1024,
                "browser_download_url": "$SAME_URL",
                "download_count": 10,
                "digest": "$digest"
              }
            ]
          }
        ]
        """.trimIndent()

    private companion object {
        const val SAME_URL = "https://github.com/acme/app/releases/download/v1.0.0/app.apk"
        const val DIGEST_OLD = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val DIGEST_NEW = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
