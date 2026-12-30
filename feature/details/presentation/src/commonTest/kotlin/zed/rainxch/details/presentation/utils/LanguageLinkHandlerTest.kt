package zed.rainxch.details.presentation.utils

import androidx.compose.ui.platform.UriHandler
import kotlin.test.Test
import kotlin.test.assertEquals

class LanguageLinkHandlerTest {
    private val actions = mutableListOf<String>()
    private val handler =
        LanguageLinkHandler(
            defaultUriHandler =
                object : UriHandler {
                    override fun openUri(uri: String) {
                        actions += "external $uri"
                    }
                },
            onTranslate = { actions += "translate $it" },
            onClearTranslation = { actions += "clear" },
            onOpenInternalMarkdown = { actions += "viewer $it" },
        )

    @Test
    fun language_links_open_the_authors_file_with_original_case_and_path() {
        val urls =
            listOf(
                "https://github.com/localsend/localsend/blob/main/support/readme/README_ZH.md",
                "https://raw.githubusercontent.com/a/b/main/README.zh-CN.md?raw=1#install",
                "https://github.com/a/b/blob/main/README.zh-Hans.markdown",
                "https://github.com/a/b/blob/main/README.md",
                "https://github.com/a/b/raw/main/docs/guide.md",
            )
        urls.forEach(handler::openUri)
        assertEquals(urls.map { "viewer $it" }, actions)
    }

    @Test
    fun external_files_and_non_blob_pages_are_not_language_switches() {
        val urls =
            listOf(
                "https://example.org/README.zh-CN.md",
                "https://github.com/a/b/issues/README.md",
                "https://github.com/a/b/blob/main/file.txt?file=README.fr.md",
            )
        urls.forEach(handler::openUri)
        assertEquals(urls.map { "external $it" }, actions)
    }

    @Test
    fun bare_language_shortcuts_keep_the_translation_fallback() {
        handler.openUri("README.CN.md")
        handler.openUri("README.md")
        assertEquals(listOf("translate zh-CN", "clear"), actions)
    }

    @Test
    fun language_links_on_other_forges_keep_the_translation_fallback() {
        handler.openUri("https://codeberg.org/a/b/src/branch/main/docs/README.zh-CN.md")
        handler.openUri("https://codeberg.org/a/b/src/branch/main/README.md#install")
        assertEquals(listOf("translate zh-CN", "clear"), actions)
    }
}
