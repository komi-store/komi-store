package zed.rainxch.search.presentation.utils

import zed.rainxch.search.presentation.model.ParsedGithubLink
import zed.rainxch.search.presentation.model.SearchSourceUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GithubUrlParserTest {
    @Test
    fun parsesTrimmedBareRepositoryReferenceForSearch() {
        val expected =
            listOf(
                ParsedGithubLink(
                    owner = "aa",
                    repo = "bb",
                    fullUrl = "https://github.com/aa/bb",
                ),
            )

        assertEquals(expected, parseGithubSearchInput("aa/bb", SearchSourceUi.GitHub))
        assertEquals(expected, parseGithubSearchInput(" \t aa/bb.git \n", SearchSourceUi.GitHub))
        assertFalse(isEntirelyGithubUrls("aa/bb"))
        assertFalse(isEntirelyGithubUrls(" \t aa/bb.git \n"))
    }

    @Test
    fun doesNotRunBareDetectionForNonGithubSources() {
        val expected =
            listOf(
                ParsedGithubLink(
                    owner = "aa",
                    repo = "bb",
                    fullUrl = "https://github.com/aa/bb",
                ),
            )

        assertTrue(parseGithubSearchInput("aa/bb", SearchSourceUi.Codeberg).isEmpty())
        assertTrue(parseGithubSearchInput("aa/bb", SearchSourceUi.CustomForge("git.example.com")).isEmpty())
        assertEquals(expected, parseGithubSearchInput("https://github.com/aa/bb.git", SearchSourceUi.GitHub))
        assertEquals(expected, parseGithubSearchInput("https://github.com/aa/bb.git", SearchSourceUi.Codeberg))
    }

    @Test
    fun validatesNormalizedBareRepositoryNameLength() {
        val repositoryAtLimit = "r".repeat(100)
        val repositoryOverLimit = "r".repeat(101)

        assertEquals(
            repositoryAtLimit,
            parseGithubSearchInput("aa/$repositoryAtLimit", SearchSourceUi.GitHub).single().repo,
        )
        assertEquals(
            repositoryAtLimit,
            parseGithubSearchInput("aa/$repositoryAtLimit.git", SearchSourceUi.GitHub).single().repo,
        )
        assertTrue(parseGithubSearchInput("aa/$repositoryOverLimit", SearchSourceUi.GitHub).isEmpty())
        assertTrue(parseGithubSearchInput("aa/$repositoryOverLimit.git", SearchSourceUi.GitHub).isEmpty())
    }

    @Test
    fun keepsClipboardParsingUrlOnly() {
        assertTrue(parseGithubUrls("aa/bb").isEmpty())
        assertFalse(isEntirelyGithubUrls("aa/bb"))
    }

    @Test
    fun preservesFullGithubUrlBehavior() {
        assertEquals(
            listOf(
                ParsedGithubLink(
                    owner = "aa",
                    repo = "bb",
                    fullUrl = "https://github.com/aa/bb",
                ),
            ),
            parseGithubUrls("https://github.com/aa/bb.git"),
        )
        assertTrue(isEntirelyGithubUrls("https://github.com/aa/bb.git"))
    }

    @Test
    fun preservesMultipleGithubUrlBehaviorForSearch() {
        val input = "https://github.com/aa/bb, https://www.github.com/cc/dd.git"

        assertEquals(
            listOf(
                ParsedGithubLink(
                    owner = "aa",
                    repo = "bb",
                    fullUrl = "https://github.com/aa/bb",
                ),
                ParsedGithubLink(
                    owner = "cc",
                    repo = "dd",
                    fullUrl = "https://github.com/cc/dd",
                ),
            ),
            parseGithubSearchInput(input, SearchSourceUi.GitHub),
        )
        assertTrue(isEntirelyGithubUrls(input))
    }

    @Test
    fun rejectsInvalidBareRepositoryReferencesForSearch() {
        val nonMatches =
            listOf(
                "https://gitlab.com/aa/bb",
                "aa/bb/issues",
                "open aa/bb please",
                "example.com/repository",
                "/aa/bb",
                "aa/bb/",
                "-aa/bb",
                "aa-/bb",
                "aa--bb/repository",
                "aa_bb/repository",
                "aa.bb/repository",
                "${"a".repeat(40)}/bb",
                "aa/.git",
                "aa/.",
                "aa/..",
                "aa/..git",
                "aa/...git",
            )

        nonMatches.forEach { input ->
            assertTrue(parseGithubSearchInput(input, SearchSourceUi.GitHub).isEmpty(), input)
            assertFalse(isEntirelyGithubUrls(input), input)
        }
    }
}
