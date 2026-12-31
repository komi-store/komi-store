package zed.rainxch.core.data.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrphanSweepTest {
    private val body = ByteArray(64) { it.toByte() }

    @Test
    fun a_bare_name_with_part_suffix_is_collected_under_the_strict_orphan_contract() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val finished = AssetFileName.scoped("owner", "repo", "foo.part")
                File(dir, finished).writeBytes(body)

                val downloader = newDownloader(dir)
                val removed = downloader.reclaimOrphanedPartials(claimedNames = emptySet())

                assertFalse(
                    File(dir, finished).exists(),
                    "every PartialNaming.isPartFile without a sidecar is an orphan partial under the strict contract",
                )
                assertEquals(1, removed)
            }
        }

    @Test
    fun a_real_finished_apk_is_not_collected() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val finished = AssetFileName.scoped("owner", "repo", "app.apk")
                File(dir, finished).writeBytes(body)

                val downloader = newDownloader(dir)
                val removed = downloader.reclaimOrphanedPartials(claimedNames = emptySet())

                assertTrue(File(dir, finished).exists(), "a normal completed APK must never be collected")
                assertEquals(0, removed)
            }
        }

    @Test
    fun a_lone_sidecar_is_collected_without_touching_a_finished_download() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val finished = AssetFileName.scoped("owner", "repo", "app.apk")
                File(dir, finished).writeBytes(body)
                val sidecar = PartialNaming.meta(AssetFileName.scoped("owner", "repo", "orphan.apk"))
                File(dir, sidecar).writeText("assetId=7\ndigest=\nsize=64\n")

                val downloader = newDownloader(dir)
                downloader.reclaimOrphanedPartials(claimedNames = emptySet())

                assertFalse(File(dir, sidecar).exists(), "an orphan sidecar is still collected")
                assertTrue(
                    File(dir, finished).exists(),
                    "collecting the sidecar must not take the finished file with it",
                )
            }
        }

    @Test
    fun a_legacy_partial_is_still_collected_by_its_shape() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val asset = AssetFileName.scoped("owner", "repo", "app.apk")
                val legacy = "$asset.part-3f2b1c4e-5a6d-4f80-9b1c-2d3e4f5a6b7c"
                File(dir, legacy).writeBytes(ByteArray(8))

                val downloader = newDownloader(dir)
                val removed = downloader.reclaimOrphanedPartials(claimedNames = emptySet())

                assertFalse(File(dir, legacy).exists(), "legacy partials are collected by shape")
                assertEquals(1, removed)
            }
        }

    @Test
    fun a_claimed_half_pair_is_left_alone() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val asset = AssetFileName.scoped("owner", "repo", "app.apk")
                val sidecar = PartialNaming.meta(asset)
                File(dir, sidecar).writeText("assetId=7\ndigest=\nsize=64\n")

                val downloader = newDownloader(dir)
                val removed = downloader.reclaimOrphanedPartials(claimedNames = setOf(asset))

                assertTrue(File(dir, sidecar).exists(), "a claim protects the pair")
                assertEquals(0, removed)
            }
        }

    @Test
    fun a_bare_canonical_partial_without_a_sidecar_is_collected() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val asset = AssetFileName.scoped("owner", "repo", "app.apk")
                val part = File(dir, PartialNaming.part(asset))
                part.writeBytes(ByteArray(8))

                val downloader = newDownloader(dir)
                val removed = downloader.reclaimOrphanedPartials(claimedNames = emptySet())

                assertFalse(part.exists(), "a bare name.part without a meta sidecar must be collected")
                assertEquals(1, removed)
            }
        }

    private fun newDownloader(dir: File) =
        DesktopDownloader(
            files = FakeFileLocations(dir),
            tokenStore = FakeTokenStore(),
            digestVerifier = StreamDigestVerifier,
            proxyConfigFlow = MutableStateFlow(ProxyConfig.System),
        )

    private suspend fun withTempDownloadsDir(block: suspend (File) -> Unit) {
        val dir = Files.createTempDirectory("komi-orphan-sweep").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
