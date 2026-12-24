package zed.rainxch.core.data.mappers

import zed.rainxch.core.domain.model.account.github.GithubRelease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateCheckWindowTest {
    @Test
    fun the_window_reads_newest_first() {
        val oldest = release(id = 1L, tag = "1.0.0", publishedAt = "2026-09-01T00:00:00Z")
        val newest = release(id = 3L, tag = "3.0.0", publishedAt = "2026-10-01T00:00:00Z")
        val middle = release(id = 2L, tag = "2.0.0", publishedAt = "2026-09-15T00:00:00Z")

        val window = listOf(oldest, newest, middle).toRawUpdateCheckWindow(limit = 50)

        assertEquals(listOf(newest.id, middle.id, oldest.id), window.map { it.id })
    }

    @Test
    fun raw_window_preserves_pre_releases_for_downstream_scope_narrowing() {
        val stable = release(id = 1L, tag = "1.0.0", publishedAt = "2026-09-01T00:00:00Z")
        val beta =
            release(
                id = 2L,
                tag = "2.0.0-beta1",
                publishedAt = "2026-10-01T00:00:00Z",
                isPrerelease = true,
            )

        val window = listOf(beta, stable).toRawUpdateCheckWindow(limit = 50)

        assertEquals(listOf(beta.id, stable.id), window.map { it.id })
    }

    @Test
    fun the_limit_keeps_the_newest_entries() {
        val releases =
            (1..5).map { index ->
                release(
                    id = index.toLong(),
                    tag = "$index.0.0",
                    publishedAt = "2026-09-0${index}T00:00:00Z",
                )
            }

        val window = releases.toRawUpdateCheckWindow(limit = 2)

        assertEquals(listOf(5L, 4L), window.map { it.id })
    }

    @Test
    fun an_empty_list_stays_empty() {
        assertTrue(emptyList<GithubRelease>().toRawUpdateCheckWindow(limit = 50).isEmpty())
    }

    private fun release(
        id: Long,
        tag: String,
        publishedAt: String,
        isPrerelease: Boolean = false,
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tag,
            name = tag,
            publishedAt = publishedAt,
            description = null,
            assets = emptyList(),
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
            isPrerelease = isPrerelease,
        )
}
