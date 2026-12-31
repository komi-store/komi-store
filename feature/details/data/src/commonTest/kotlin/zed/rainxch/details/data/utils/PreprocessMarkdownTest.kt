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

    @Test
    fun keeps_html_entities_and_relative_links_literal_inside_a_code_sample() {
        val code = "```html\n<img src=\"demo.png\">\n\n\n&amp; [run](run.sh)\n```"
        val readme = "<b>Example</b>\n\n$code\n\n[run](run.sh)"

        assertEquals("**Example**\n\n$code\n\n[run](${baseUrl}run.sh)", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun a_reference_definition_in_a_sample_does_not_override_the_document_link() {
        val code = "~~~markdown\n[guide]: example.md\n~~~"
        val readme = "[guide]: actual.md\n\n[Read][guide]\n\n$code"

        assertEquals("[Read](${baseUrl}actual.md)\n\n$code", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun only_a_matching_fence_of_at_least_the_opening_width_ends_a_sample() {
        val code = "  ````md\r\n```\r\n~~~\r\n````text\r\n<b>raw</b>\r\n `````"
        val readme = "$code\n<b>after</b>"

        assertEquals("$code\n**after**", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun a_details_wrapper_stays_wider_than_the_code_inside_it() {
        val code = "````html\n<br>\n````"
        val readme = "<details>\n<summary>Setup</summary>\n$code\n</details>"

        assertEquals("`````ghs-details|Setup\n$code\n`````", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun an_unclosed_sample_stays_literal_to_the_end_of_the_document() {
        val readme = "```sh\necho '<br>'\n```\n\n~~~html\n<div>hello</div>  "

        assertEquals(readme, preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun a_sample_inside_a_list_item_stays_literal() {
        val inItem = "1. ```sh\n   echo '<br>'\n   ```\n2. Next"
        val nested = "- Step\n\n    ```sh\n    echo '<br>'\n    ```"
        val readme = "$inItem\n\n$nested\n<b>after</b>"

        assertEquals("$inItem\n\n$nested\n**after**", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun every_line_of_a_sample_in_a_quote_is_quoted() {
        val readme = "<blockquote>\n<b>Tip</b>\n\n```sh\necho '<br>'\n```\n</blockquote>"

        assertEquals("> **Tip**\n> \n> ```sh\n> echo '<br>'\n> ```", preprocessMarkdown(readme, baseUrl))
    }

    @Test
    fun a_sample_inside_a_superscript_is_not_lost() {
        val code = "```sh\nls\n```"

        assertEquals("x²\n\n$code", preprocessMarkdown("x<sup>2</sup>\n<sup>\n$code\n</sup>", baseUrl))
    }

    @Test
    fun a_literal_marker_and_inline_backticks_do_not_swallow_surrounding_prose() {
        val code = "```sh\necho '<br>'\n```"
        val prefix = "```inline``` \u0000code0\u0000"

        assertEquals("$prefix\n**before**\n$code", preprocessMarkdown("$prefix\n<b>before</b>\n$code", baseUrl))
    }
}
