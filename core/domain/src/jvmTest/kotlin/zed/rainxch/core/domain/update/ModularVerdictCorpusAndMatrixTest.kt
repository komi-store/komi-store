package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.confirmInstall
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModularVerdictCorpusAndMatrixTest {
    private val matcher = ApkTestMatcher

    @Test
    fun corpus_tags_are_totally_classified_and_same_system_ordering_is_antisymmetric_and_transitive() {
        val stream = javaClass.classLoader.getResourceAsStream("asset-replay/corpus.tsv")
        val lines = assertNotNull(stream, "asset-replay/corpus.tsv missing").bufferedReader().readLines()
        assertTrue(lines.size >= 2_000, "expected >= 2000 corpus lines, got ${lines.size}")

        val tagsByRepo = linkedMapOf<String, MutableList<String>>()
        lines
            .map { it.split('\t') }
            .filter { it.size >= 2 }
            .forEach { cols ->
                tagsByRepo.getOrPut(cols[0]) { mutableListOf() }.add(cols[1])
            }
        assertTrue(tagsByRepo.size >= 40, "expected >= 40 repos, got ${tagsByRepo.size}")
        tagsByRepo.values.flatten().forEach { assertTotalClassification(VersionCoordinate.classify(it)) }
        tagsByRepo.forEach { (repo, tags) -> verifyRepoOrdering(repo, tags) }
    }

    @Test
    fun representative_real_world_and_adversarial_tags_classify_without_collision() {
        val installerXChain = listOf("26.05", "26.05.01", "26.09", "26.12", "26.13").map { VersionCoordinate.classify(it) }
        assertTrue(installerXChain.all { it is VersionCoordinate.SemVerTuple })
        for (i in 0 until installerXChain.lastIndex) {
            assertEquals(-1, VersionCoordinate.compareCore(installerXChain[i], installerXChain[i + 1]))
        }
        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify("26.10.cb9a24d"))

        val fireTools = listOf("25.07", "25.07.1", "25.09", "25.09.1").map { VersionCoordinate.classify(it) }
        assertTrue(fireTools.all { it is VersionCoordinate.SemVerTuple })
        for (i in 0 until fireTools.lastIndex) {
            assertEquals(-1, VersionCoordinate.compareCore(fireTools[i], fireTools[i + 1]))
        }

        val smartTube = VersionCoordinate.classify("32.56s")
        assertEquals(VersionCoordinate.SemVerTuple(listOf(32L, 56L), nonPreReleaseSuffix = "s"), smartTube)
        assertEquals(1, VersionCoordinate.compareCore(smartTube, VersionCoordinate.classify("32.54")))

        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify("canary-29001"))
        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify("build-845"))
        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify(".r1086.2650830c"))
        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify("nightly-20261201"))
        assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify("nightly"))
        assertEquals(VersionCoordinate.PureInt(1261L), VersionCoordinate.classify("1261"))
        assertEquals(VersionCoordinate.SemVerTuple(listOf(1L, 12L, 2L)), VersionCoordinate.classify("1.12.2+2"))
        assertEquals(
            VersionCoordinate.SemVerTuple(listOf(11L, 4L, 2L), nonPreReleaseSuffix = "5469"),
            VersionCoordinate.classify("release-11.4.2-5469"),
        )
        assertEquals(VersionCoordinate.SemVerTuple(listOf(24L, 0L)), VersionCoordinate.classify("THUNDERBIRD_24_0"))
        assertEquals(VersionCoordinate.SemVerTuple(listOf(24L, 0L)), VersionCoordinate.classify("K9MAIL_24_0"))
        assertEquals(VersionCoordinate.SemVerTuple(listOf(25L, 0L), preRelease = "b1"), VersionCoordinate.classify("THUNDERBIRD_25_0b1"))
        assertEquals(
            1,
            VersionCoordinate.compareSameSystem(VersionCoordinate.classify("4.22.6-patch1"), VersionCoordinate.classify("4.22.6")),
        )
        assertEquals(0, VersionCoordinate.compareCore(VersionCoordinate.classify("4.22.6-patch1"), VersionCoordinate.classify("4.22.6")))
        assertEquals(
            -1,
            VersionCoordinate.compareSameSystem(
                VersionCoordinate.classify("beta-1.9.0"),
                VersionCoordinate.classify("beta-1.10.0"),
            ),
        )
        assertEquals(-1, VersionCoordinate.compareSameSystem(VersionCoordinate.classify("v2"), VersionCoordinate.classify("v10")))
        assertEquals(-1, VersionCoordinate.compareSameSystem(VersionCoordinate.classify("v10"), VersionCoordinate.classify("v10.1")))

        val calVer = VersionCoordinate.classify("2026.12.01")
        assertEquals(VersionCoordinate.YearCalVer(listOf(2026L, 12L, 1L)), calVer)
        assertEquals(calVer, VersionCoordinate.classify("20261201"))
        assertFalse(VersionMath.versionsReconcilable("2026.12.01", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("2026.12.01", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("nightly-20261201", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("build-845", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("1261", "1.5.0"))
    }

    @Test
    fun channel_switch_matrix_same_system_decides_cleanly() {
        val coreUpgrade =
            decide(
                app = domainApp(installedVersion = "1.2.0", includePreReleases = true),
                binding = bound(id = 10L, assetId = 100L, publishedAt = "2026-11-01T00:00:00Z"),
                releases =
                    listOf(
                        release(11L, "1.3.0-beta.1", "2026-11-05T00:00:00Z", isPre = true),
                        release(10L, "1.2.0", "2026-11-01T00:00:00Z"),
                    ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, coreUpgrade.result.availability)
        assertEquals(UpdateReason.VERSION_ADVANCED, coreUpgrade.result.reason)

        val sameCoreNewerPre =
            decide(
                app = domainApp(installedVersion = "1.2.0", includePreReleases = true),
                binding = bound(id = 10L, assetId = 100L, publishedAt = "2026-11-01T00:00:00Z"),
                releases =
                    listOf(
                        release(12L, "1.2.0-nightly.20261220", "2026-12-20T00:00:00Z", isPre = true),
                        release(10L, "1.2.0", "2026-11-01T00:00:00Z"),
                    ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, sameCoreNewerPre.result.availability)

        val sameCoreOlderPre =
            decide(
                app = domainApp(installedVersion = "1.2.0", includePreReleases = true),
                binding = bound(id = 10L, assetId = 100L, publishedAt = "2026-11-01T00:00:00Z"),
                releases =
                    listOf(
                        release(11L, "1.2.0-rc1", "2026-10-25T00:00:00Z", isPre = true),
                        release(10L, "1.2.0", "2026-11-01T00:00:00Z"),
                    ),
            )
        assertEquals(UpdateAvailability.UpToDate, sameCoreOlderPre.result.availability)

        val graduation =
            decide(
                app = domainApp(installedVersion = "1.2.0-rc1", includePreReleases = false),
                binding = bound(id = 9L, assetId = 90L, publishedAt = "2026-11-10T00:00:00Z"),
                releases =
                    listOf(
                        release(10L, "1.2.0", "2026-11-01T00:00:00Z"),
                        release(9L, "1.2.0-rc1", "2026-11-10T00:00:00Z", isPre = true),
                    ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, graduation.result.availability)
    }

    @Test
    fun heterogeneous_timelines_and_stable_downgrade_decide_cleanly() {
        val downgradeToStable =
            decide(
                app = domainApp(installedVersion = "2.1.0-rc1", includePreReleases = false),
                binding = bound(id = 20L, assetId = 200L, publishedAt = "2026-12-01T00:00:00Z"),
                releases =
                    listOf(
                        release(20L, "2.1.0-rc1", "2026-12-01T00:00:00Z", isPre = true),
                        release(19L, "2.0.5", "2026-11-20T00:00:00Z"),
                    ),
            )
        assertEquals(UpdateAvailability.UpToDate, downgradeToStable.result.availability)
        assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, downgradeToStable.result.advisory)

        for (heterogeneousTag in listOf("nightly", "nightly-20261201", "2026.12.01", "build-845", "1261")) {
            val forward =
                decide(
                    app = domainApp(installedVersion = "1.5.0", includePreReleases = true),
                    binding = bound(id = 10L, assetId = 100L, publishedAt = "2026-11-01T00:00:00Z"),
                    releases = listOf(release(20L, heterogeneousTag, "2026-12-01T00:00:00Z", isPre = true)),
                )
            assertEquals(UpdateAvailability.UpdateAvailable, forward.result.availability, "forward failed for $heterogeneousTag")
            val backward =
                decide(
                    app = domainApp(installedVersion = heterogeneousTag, includePreReleases = false),
                    binding = bound(id = 20L, assetId = 200L, publishedAt = "2026-11-01T00:00:00Z"),
                    releases = listOf(release(21L, "1.5.0", "2026-12-01T00:00:00Z")),
                )
            assertEquals(UpdateAvailability.UpdateAvailable, backward.result.availability, "backward failed for $heterogeneousTag")
        }
    }

    @Test
    fun adversarial_counterexamples_hold() {
        val backport =
            decide(
                app = domainApp(installedVersion = "2.1.0", includePreReleases = false),
                binding = bound(id = 20L, assetId = 200L, publishedAt = "2026-11-10T00:00:00Z"),
                releases =
                    listOf(
                        release(25L, "1.9.15", "2026-12-20T00:00:00Z"),
                        release(20L, "2.1.0", "2026-11-10T00:00:00Z"),
                    ),
            )
        assertEquals(UpdateAvailability.UpToDate, backport.result.availability)
        assertNull(backport.result.advisory)

        val sideloadedHigher =
            decide(
                app = domainApp(installedVersion = "2.2.0", includePreReleases = false),
                binding = InstallBindingState.Unbound,
                releases = listOf(release(30L, "2.1.1", "2026-12-23T00:00:00Z")),
                systemLastUpdateTimeMs = 1_765_324_800_000L,
            )
        assertEquals(UpdateAvailability.UpToDate, sideloadedHigher.result.availability)

        val rollingBatch = admit(listOf(release(50L, "nightly", "2026-12-20T00:00:00Z", isPre = true)))
        val rollingNarrow =
            ScopeNarrower.narrow(
                rollingBatch,
                UpdateEvaluationInput(
                    app = domainApp(installedVersion = "nightly", includePreReleases = true),
                    binding = InstallBindingState.Unbound,
                    systemVersionCode = 1L,
                ),
                matcher,
            )
        assertNull(rollingNarrow.installedAnchor)
    }

    @Test
    fun ingress_gate_isolates_js_post_processing_and_enforces_level_a_and_b() {
        val jsProcessed = assertNotNull(IngressGate.admit(jsPostProcessedWindow()))
        val admittedAsset =
            jsProcessed.releases
                .single()
                .assets
                .single()
        assertEquals(DIGEST_A, admittedAsset.downloadDigest)
        assertEquals(4096L, admittedAsset.downloadSize)
        assertNull(admittedAsset.artifactDigest)
        assertNull(admittedAsset.artifactSize)

        assertNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "bad-id",
                    observedAtMonotonicMs = 1L,
                    sourceProfile = SourceContractProfile.githubDirect(),
                    rawReleases = listOf(RawReleaseEntry(id = 0L, tagName = "1.0.0")),
                ),
            ),
        )
        val levelB = assertNotNull(IngressGate.admit(mixedGoodAndBadAssetsWindow()))
        assertEquals(1, levelB.droppedAssetCount)
        assertEquals(
            listOf("good.apk"),
            levelB.releases
                .single()
                .assets
                .map { it.name },
        )
    }

    @Test
    fun nightly_install_settlement_decouples_apk_version_name() {
        val nightlyLatest =
            domainApp(installedVersion = "nightly", includePreReleases = true).copy(
                latestVersion = "nightly",
                latestReleaseId = 500L,
                latestAssetId = 5000L,
                latestAssetDigest = DIGEST_A,
                latestVersionCode = null,
                isUpdateAvailable = true,
            )
        assertFalse(settle(nightlyLatest, SettlementSpec("nightly", 500L, 5000L, DIGEST_A, "1.0.0", 1L)).isUpdateAvailable)
    }

    @Test
    fun manual_older_and_ahead_prerelease_settle_purely_on_cloud_coordinates() {
        val v13Latest =
            domainApp(installedVersion = "1.0.0").copy(
                latestVersion = "1.3.0",
                latestReleaseId = 130L,
                latestAssetId = 1300L,
                latestAssetDigest = DIGEST_B,
                latestVersionCode = null,
                isUpdateAvailable = true,
            )
        assertTrue(settle(v13Latest, SettlementSpec("1.2.0", 120L, 1200L, DIGEST_A, "1.2.0", 120L)).isUpdateAvailable)
        assertFalse(settle(v13Latest, SettlementSpec("1.4.0-beta1", 140L, 1400L, DIGEST_C, "1.4.0-beta1", 140L)).isUpdateAvailable)
    }

    @Test
    fun local_ahead_of_remote_five_conjunction_has_zero_false_positives() {
        val truePulled =
            decide(
                app = domainApp(installedVersion = "2.2.0", includePreReleases = true),
                binding = bound(id = 951L, assetId = 9510L, publishedAt = "2026-12-20T00:00:00Z"),
                releases = listOf(release(950L, "2.1.0", "2026-12-10T00:00:00Z")),
            )
        assertEquals(UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE, truePulled.result.advisory)

        val pushedOutByFiftyPatches =
            decide(
                app = domainApp(installedVersion = "2.1.0", includePreReleases = true),
                binding = bound(id = 900L, assetId = 9000L, publishedAt = "2026-11-01T00:00:00Z"),
                releases = (901L..950L).map { id -> release(id, "1.9.${id - 900L}", "2026-12-01T00:00:00Z") },
            )
        assertNull(pushedOutByFiftyPatches.result.advisory)

        val preReleaseTurnedOff =
            decide(
                app = domainApp(installedVersion = "2.1.0-rc1", includePreReleases = false),
                binding = bound(id = 951L, assetId = 9510L, publishedAt = "2026-12-20T00:00:00Z"),
                releases = listOf(release(950L, "2.0.5", "2026-12-10T00:00:00Z")),
            )
        assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, preReleaseTurnedOff.result.advisory)

        val rollingCiGap =
            decide(
                app = domainApp(installedVersion = "nightly", includePreReleases = true),
                binding = bound(id = 951L, assetId = 9510L, publishedAt = "2026-12-20T00:00:00Z"),
                releases = listOf(release(950L, "2.0.5", "2026-12-10T00:00:00Z")),
            )
        assertNull(rollingCiGap.result.advisory)

        val siblingOnly =
            decide(
                app = domainApp(installedVersion = "2.2.0", includePreReleases = true).copy(assetFilterRegex = "^my-app-.*\\.apk$"),
                binding = bound(id = 951L, assetId = 9510L, publishedAt = "2026-12-20T00:00:00Z"),
                releases = listOf(release(950L, "2.1.0", "2026-12-10T00:00:00Z", assetName = "other-app-2.1.0.apk")),
            )
        assertNull(siblingOnly.result.advisory)
    }

    private fun assertTotalClassification(coord: VersionCoordinate) {
        if (coord is VersionCoordinate.OpaqueOrRolling && coord.orderedSubCoordinate == null) {
            assertFalse(VersionCoordinate.sameSystem(coord, coord))
            assertNull(VersionCoordinate.compareCore(coord, coord))
        } else {
            assertTrue(VersionCoordinate.sameSystem(coord, coord))
            assertEquals(0, VersionCoordinate.compareCore(coord, coord))
        }
    }

    private fun verifyRepoOrdering(
        repo: String,
        tags: List<String>,
    ) {
        tags
            .distinct()
            .map { VersionCoordinate.classify(it) }
            .filterNot { it is VersionCoordinate.OpaqueOrRolling }
            .groupBy { it::class }
            .values
            .forEach { coords -> verifyGroupOrdering(repo, coords.take(25)) }
    }

    private fun verifyGroupOrdering(
        repo: String,
        sample: List<VersionCoordinate>,
    ) {
        for (a in sample) {
            for (b in sample) {
                val ab = VersionCoordinate.compareCore(a, b)
                val ba = VersionCoordinate.compareCore(b, a)
                if (ab != null && ba != null) {
                    assertEquals(-sign(ab), sign(ba), "antisymmetry failed in $repo: $a vs $b")
                    verifyTransitivity(repo, sample, a, b, ab)
                }
            }
        }
    }

    private fun verifyTransitivity(
        repo: String,
        sample: List<VersionCoordinate>,
        a: VersionCoordinate,
        b: VersionCoordinate,
        ab: Int,
    ) {
        for (c in sample) {
            val bc = VersionCoordinate.compareCore(b, c)
            val ac = VersionCoordinate.compareCore(a, c)
            if (bc != null && ac != null) {
                if (ab < 0 && bc < 0) assertTrue(ac < 0, "transitivity failed in $repo: $a < $b < $c")
                if (ab == 0 && bc == 0) assertEquals(0, ac, "eq transitivity failed in $repo: $a == $b == $c")
            }
        }
    }

    private fun jsPostProcessedWindow(): RawWindowInput =
        RawWindowInput(
            batchId = "js-1",
            observedAtMonotonicMs = 10L,
            sourceProfile = SourceContractProfile.jsDynamic("example.test"),
            rawReleases =
                listOf(
                    RawReleaseEntry(
                        id = null,
                        tagName = "1.0.0",
                        publishedAt = "2026-12-01T00:00:00Z",
                        assets =
                            listOf(
                                RawAssetEntry(
                                    name = "bundle.zip",
                                    downloadUrl = "https://example.test/bundle.zip",
                                    downloadSize = 4096L,
                                    downloadDigest = DIGEST_A,
                                    hasPostProcessing = true,
                                    internalArtifactSize = null,
                                    internalArtifactDigest = null,
                                ),
                            ),
                    ),
                ),
        )

    private fun mixedGoodAndBadAssetsWindow(): RawWindowInput =
        RawWindowInput(
            batchId = "lvl-b",
            observedAtMonotonicMs = 1L,
            sourceProfile = SourceContractProfile.githubDirect(),
            rawReleases =
                listOf(
                    RawReleaseEntry(
                        id = 1L,
                        tagName = "1.0.0",
                        publishedAt = "2026-12-01T00:00:00Z",
                        assets =
                            listOf(
                                RawAssetEntry(id = 10L, name = "zero.apk", downloadUrl = "https://x/z.apk", downloadSize = 0L),
                                RawAssetEntry(id = 11L, name = "good.apk", downloadUrl = "https://x/g.apk", downloadSize = 2048L),
                            ),
                    ),
                ),
        )

    private data class SettlementSpec(
        val tag: String,
        val releaseId: Long,
        val assetId: Long,
        val digest: String,
        val apkVersionName: String,
        val apkVersionCode: Long,
    )

    private fun settle(
        base: InstalledApp,
        spec: SettlementSpec,
    ): InstalledApp =
        base.confirmInstall(
            tag = spec.tag,
            releaseId = spec.releaseId,
            assetId = spec.assetId,
            assetDigest = spec.digest,
            releasePublishedAt = "2026-12-20T00:00:00Z",
            assetName = "app-${spec.tag}.apk",
            assetUrl = "https://example.test/app-${spec.tag}.apk",
            versionName = spec.apkVersionName,
            versionCode = spec.apkVersionCode,
            signingFingerprint = null,
            at = 100L,
        )

    private fun decide(
        app: InstalledApp,
        binding: InstallBindingState,
        releases: List<RawReleaseEntry>,
        systemVersionCode: Long = 100L,
        systemLastUpdateTimeMs: Long? = null,
    ): ArbiterDecision.Final {
        val batch = admit(releases)
        val input =
            UpdateEvaluationInput(
                app = app,
                binding = binding,
                systemVersionCode = systemVersionCode,
                systemLastUpdateTimeMs = systemLastUpdateTimeMs,
                canReadInstalledFile = false,
            )
        val narrowed = ScopeNarrower.narrow(batch, input, matcher)
        return assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input))
    }

    private fun admit(releases: List<RawReleaseEntry>): ObservationBatch =
        assertNotNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "test-batch",
                    observedAtMonotonicMs = 1_000L,
                    sourceProfile = SourceContractProfile.githubDirect(),
                    rawReleases = releases,
                ),
            ),
        )

    private fun release(
        id: Long,
        tag: String,
        publishedAt: String,
        isPre: Boolean = false,
        assetName: String = "app-$tag.apk",
    ): RawReleaseEntry =
        RawReleaseEntry(
            id = id,
            tagName = tag,
            publishedAt = publishedAt,
            isPrerelease = isPre,
            assets =
                listOf(
                    RawAssetEntry(
                        id = id * 10L,
                        name = assetName,
                        downloadUrl = "https://example.test/$tag/$assetName",
                        downloadSize = 1024L,
                    ),
                ),
        )

    private fun bound(
        id: Long,
        assetId: Long,
        publishedAt: String,
        digest: String? = null,
    ): InstallBindingState.VerifiedBound =
        InstallBindingState.VerifiedBound(
            releaseId = id,
            assetId = assetId,
            assetDigest = digest,
            releasePublishedAt = publishedAt,
            boundAt = 1_000L,
        )

    private fun domainApp(
        installedVersion: String,
        includePreReleases: Boolean = false,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.app",
            repoId = 1L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://example.test/owner/repo",
            installedVersion = installedVersion,
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            includePreReleases = includePreReleases,
            systemArchitecture = SystemArchitecture.AARCH64.name,
            fileExtension = "apk",
            installedVersionCode = 100L,
        )

    @Test
    fun scopeNarrowerMatchesPipeSeparatedMultiTokenPin() {
        val batch =
            admit(
                listOf(
                    RawReleaseEntry(
                        id = 700L,
                        tagName = "v3.0.0",
                        publishedAt = "2026-04-01T00:00:00Z",
                        assets =
                            listOf(
                                RawAssetEntry(
                                    id = 7001L,
                                    name = "app-3.0.0-arm64-play.apk",
                                    downloadUrl = "https://example.test/arm64-play.apk",
                                    downloadSize = 1024L,
                                ),
                                RawAssetEntry(
                                    id = 7002L,
                                    name = "app-3.0.0-universal-play.apk",
                                    downloadUrl = "https://example.test/universal-play.apk",
                                    downloadSize = 1024L,
                                ),
                                RawAssetEntry(
                                    id = 7003L,
                                    name = "app-3.0.0-universal-foss.apk",
                                    downloadUrl = "https://example.test/universal-foss.apk",
                                    downloadSize = 1024L,
                                ),
                            ),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app =
                    domainApp(installedVersion = "v2.0.0").copy(
                        preferredAssetTokens = "universal|foss",
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
            )
        val narrowed = ScopeNarrower.narrow(batch, input, ApkTestMatcher)
        val matched = assertNotNull(narrowed.matchedTarget)
        assertEquals("app-3.0.0-universal-foss.apk", matched.asset.name)
        assertEquals(false, matched.variantWasLost)
    }

    private fun sign(v: Int): Int =
        when {
            v < 0 -> -1
            v > 0 -> 1
            else -> 0
        }

    private object ApkTestMatcher : AssetPlatformMatcher {
        override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
    }

    private companion object {
        const val DIGEST_A = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val DIGEST_B = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4"
        const val DIGEST_C = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4"
    }
}
