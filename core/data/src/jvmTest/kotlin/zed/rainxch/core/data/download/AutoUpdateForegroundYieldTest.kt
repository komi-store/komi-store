package zed.rainxch.core.data.download

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.OrchestratedDownload
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoUpdateForegroundYieldTest {
    @Test
    fun activeAssetCompletesWhileNextAssetYieldsWhenForegroundUiWorkBecomesActive() =
        runBlocking {
            val gateway = RecordingGateway()
            val reporter = RecordingDiagnosticReporter()
            val policy =
                AutoUpdateForegroundYieldPolicy(
                    gateway = gateway,
                    downloadOrchestrator = StubUserDownloadOrchestrator(active = false),
                    reporter = reporter,
                )
            val started = CopyOnWriteArrayList<String>()
            var fgLease: NetworkGateway.Lease? = null

            val outcome =
                try {
                    policy.runBatch(
                        apps = listOf("AppOne", "AppTwo", "AppThree"),
                        appNameOf = { it },
                        onUpdateApp = { app ->
                            started.add(app)
                            if (app == "AppOne") {
                                // Foreground UI activity begins mid-download: AppOne finishes, AppTwo yields.
                                val admission =
                                    gateway.admit(
                                        egress =
                                            NetworkEgress(
                                                host = "api.github.com",
                                                credentialGroup = "github-core:auth#1",
                                                trafficClass = NetworkTrafficClass.InteractiveUi,
                                                source = NetworkSource.Details,
                                                sourceKey = "api.github.com",
                                            ),
                                        context =
                                            NetworkAttemptContext(
                                                operationId = "fg-details",
                                                owner = "details",
                                                attemptId = "1",
                                                demand = TaskDemand.ForegroundNeeded,
                                                userInitiated = true,
                                            ),
                                    )
                                fgLease = (admission as NetworkGateway.Admission.Grant).lease
                                assertTrue(gateway.hasActiveForegroundWork())
                            }
                        },
                    )
                } finally {
                    fgLease?.let { gateway.release(it) }
                }

            assertFalse(gateway.hasActiveForegroundWork())
            assertEquals(listOf("AppOne"), started, "Must finish in-flight AppOne and not start AppTwo/AppThree")
            assertEquals(listOf("AppOne"), outcome.successfulApps)
            assertTrue(outcome.failedApps.isEmpty(), "Yielded apps must never be counted in failedApps")
            assertTrue(outcome.yieldedToForeground)
            assertEquals(listOf("AppTwo", "AppThree"), outcome.remainingApps)
            assertTrue(
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .any { it.fallbackKind == AutoUpdateForegroundYieldPolicy.FALLBACK_YIELDED_TO_FOREGROUND },
            )
        }

    @Test
    fun batchYieldsImmediatelyBeforeFirstAssetWhenManualUserDownloadIsActive() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val policy =
                AutoUpdateForegroundYieldPolicy(
                    gateway = RecordingGateway(),
                    downloadOrchestrator = StubUserDownloadOrchestrator(active = true),
                    reporter = reporter,
                )
            val started = AtomicInteger(0)

            val outcome =
                policy.runBatch(
                    apps = listOf("AppA", "AppB"),
                    appNameOf = { it },
                    onUpdateApp = { started.incrementAndGet() },
                )

            assertEquals(0, started.get())
            assertTrue(outcome.yieldedToForeground)
            assertTrue(outcome.failedApps.isEmpty())
            assertEquals(listOf("AppA", "AppB"), outcome.remainingApps)
        }

    @Test
    fun directDigestMismatchDeletesCorruptFileAndBlocksWithoutRefetch() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-autoupdate-direct-digest").toFile()
            try {
                val directBad = File(dir, "direct-bad.apk").apply { writeText("corrupt") }
                val refetchCalls = AtomicInteger(0)

                assertFailsWith<IllegalStateException> {
                    AutoUpdateForegroundYieldPolicy.verifyDigestOrDirectRefetch(
                        appName = "DirectApp",
                        filePath = directBad.absolutePath,
                        expectedDigest = "sha256:cea23dd4b87e8b00d19fb9ccaaef93e97353c7353e2070f3baf05aeb3995dff4",
                        usedMirror = false,
                        digestVerifier = ContentMatchVerifier,
                        deleteFile = { File(it).delete() },
                        directRefetch = {
                            refetchCalls.incrementAndGet()
                            null
                        },
                    )
                }
                assertFalse(directBad.exists(), "Corrupt downloaded file must be deleted on digest failure")
                assertEquals(0, refetchCalls.get(), "Direct download mismatch must not refetch again")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun mirrorDigestMismatchDeletesBadFileAndAllowsSingleDirectRefetch() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-autoupdate-mirror-digest").toFile()
            try {
                val mirrorBad = File(dir, "mirror-bad.apk").apply { writeText("corrupt-mirror") }
                val directGood = File(dir, "direct-good.apk")
                val refetchCalls = AtomicInteger(0)
                val verifiedPath =
                    AutoUpdateForegroundYieldPolicy.verifyDigestOrDirectRefetch(
                        appName = "MirrorApp",
                        filePath = mirrorBad.absolutePath,
                        expectedDigest = "sha256:cea23dd4b87e8b00d19fb9ccaaef93e97353c7353e2070f3baf05aeb3995dff4",
                        usedMirror = true,
                        digestVerifier = ContentMatchVerifier,
                        deleteFile = { File(it).delete() },
                        directRefetch = {
                            refetchCalls.incrementAndGet()
                            directGood.writeText("valid-bytes")
                            directGood.absolutePath
                        },
                    )
                assertFalse(mirrorBad.exists(), "Corrupt mirror file must be deleted before direct refetch")
                assertEquals(1, refetchCalls.get())
                assertEquals(directGood.absolutePath, verifiedPath)

                val mirrorBad2 = File(dir, "mirror-bad2.apk").apply { writeText("corrupt1") }
                val directBad2 = File(dir, "direct-bad2.apk")
                assertFailsWith<IllegalStateException> {
                    AutoUpdateForegroundYieldPolicy.verifyDigestOrDirectRefetch(
                        appName = "MirrorApp2",
                        filePath = mirrorBad2.absolutePath,
                        expectedDigest = "sha256:cea23dd4b87e8b00d19fb9ccaaef93e97353c7353e2070f3baf05aeb3995dff4",
                        usedMirror = true,
                        digestVerifier = ContentMatchVerifier,
                        deleteFile = { File(it).delete() },
                        directRefetch = {
                            directBad2.writeText("still-corrupt")
                            directBad2.absolutePath
                        },
                    )
                }
                assertFalse(mirrorBad2.exists())
                assertFalse(directBad2.exists(), "Failed direct refetch file must also be deleted")
            } finally {
                dir.deleteRecursively()
            }
        }

    private object ContentMatchVerifier : DigestVerifier {
        override suspend fun computeSha256(filePath: String): String? = null

        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? = if (File(filePath).readText() == "valid-bytes") null else "sha256 mismatch"
    }
}

private class StubUserDownloadOrchestrator(
    private val active: Boolean,
) : DownloadOrchestrator {
    override val downloads: StateFlow<Map<String, OrchestratedDownload>> = MutableStateFlow(emptyMap())

    override fun observe(packageName: String): Flow<OrchestratedDownload?> = MutableStateFlow(null)

    override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

    override suspend fun downgradeToDeferred(packageName: String) = Unit

    override suspend fun cancel(packageName: String) = Unit

    override suspend fun resume(packageName: String) = Unit

    override suspend fun retry(packageName: String) = Unit

    override suspend fun discard(packageName: String) = Unit

    override suspend fun installPending(packageName: String): InstallOutcome? = null

    override fun dismiss(packageName: String) = Unit

    override fun hasActiveUserDownload(): Boolean = active
}
