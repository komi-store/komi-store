package zed.rainxch.core.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class StarredReleaseLookupTest {
    @Test
    fun large_list_keeps_order_and_concurrency_limit() =
        runBlocking {
            var active = 0
            var peak = 0
            val repos = (1..10_000).toList()
            val releases =
                repos.lookupStarredReleases { id ->
                    active++
                    peak = maxOf(peak, active)
                    yield()
                    if (id % 2 == 0) yield()
                    active--
                    "release-$id"
                }

            assertEquals(25, peak)
            assertEquals(repos.map { "release-$it" }, releases)
        }

    @Test
    fun a_stalled_release_leaves_its_row_unknown_without_blocking_the_rest() =
        runBlocking {
            val releases =
                listOf(1, 2, 3).lookupStarredReleases(timeoutMs = 100) { id ->
                    if (id == 2) awaitCancellation()
                    "release-$id"
                }

            assertEquals("release-1", releases.first())
            assertNull(releases[1])
            assertEquals("release-3", releases.last())
        }

    @Test
    fun cancelled_lookup_aborts_the_sync_instead_of_committing_partial_rows() {
        assertFailsWith<CancellationException> {
            runBlocking {
                listOf(1, 2).lookupStarredReleases { id ->
                    if (id == 1) throw CancellationException("Cancelled sync")
                    awaitCancellation()
                }
            }
        }
    }
}
