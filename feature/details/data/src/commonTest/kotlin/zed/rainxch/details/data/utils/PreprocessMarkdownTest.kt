package zed.rainxch.details.data.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class PreprocessMarkdownTest {
    private val baseUrl = "https://raw.githubusercontent.com/komi-store/komi-store/main/"
    private val linkBaseUrl = "https://github.com/komi-store/komi-store/blob/main/"

    @Test
    fun an_html_table_becomes_plain_blocks_without_code_indentation() {
        val readme =
            """
            <table align="center">
              <tr>
                <td align="center">
                  <a href="https://github.com/rainxchzed"><b>rainxchzed</b></a>
                  <br />
                  <img src="https://img.shields.io/badge/Creator-3D4654?style=flat-square" alt="Creator" />
                </td>
              </tr>
            </table>
            """.trimIndent()

        assertEquals(
            "[**rainxchzed**](https://github.com/rainxchzed)\n\n**Creator**",
            preprocessMarkdown(readme, baseUrl, linkBaseUrl),
        )
    }

    @Test
    fun indented_code_outside_a_table_keeps_its_indentation() {
        val readme = "Run it:\n\n    ./gradlew run"

        assertEquals(readme, preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun linked_html_img_preserves_outer_link_and_pixel_dimensions_without_truncation() {
        val readme =
            """<a href="docs/user.md"><img src="assets/avatar.png" width="48" height="48" alt="Alice"></a>"""

        assertEquals(
            "[![Alice](https://raw.githubusercontent.com/komi-store/komi-store/main/assets/avatar.png#ghs-wh=48x48)]" +
                "(https://github.com/komi-store/komi-store/blob/main/docs/user.md)",
            preprocessMarkdown(readme, baseUrl, linkBaseUrl),
        )
    }

    @Test
    fun percentage_width_banner_does_not_inject_fixed_pixel_dimensions() {
        val readme = """<img src="assets/banner.png" width="100%" alt="Banner" />"""

        assertEquals(
            "![Banner](https://raw.githubusercontent.com/komi-store/komi-store/main/assets/banner.png)",
            preprocessMarkdown(readme, baseUrl, linkBaseUrl),
        )
    }

    @Test
    fun linked_markdown_image_resolves_inner_and_outer_relative_urls_cleanly() {
        val readme = "[![Badge](assets/icon.png)](docs/guide.md)"

        assertEquals(
            "[![Badge](https://raw.githubusercontent.com/komi-store/komi-store/main/assets/icon.png)]" +
                "(https://github.com/komi-store/komi-store/blob/main/docs/guide.md)",
            preprocessMarkdown(readme, baseUrl, linkBaseUrl),
        )
    }
}
