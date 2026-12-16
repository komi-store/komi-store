package zed.rainxch.details.presentation.about

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AboutMarkdownBlocksTest {
    @Test
    fun blank_markdown_produces_no_blocks() {
        assertEquals(emptyList<String>(), splitMarkdownIntoBlocks(""))
        assertEquals(emptyList<String>(), splitMarkdownIntoBlocks("  \n\n "))
    }

    @Test
    fun splits_top_level_blocks_without_breaking_fenced_code() {
        val markdown =
            """
            # Title

            Intro paragraph.

            ![shot](https://example.invalid/shot.png)

            ```kotlin
            val a = 1

            val b = 2
            ```

            Outro paragraph.
            """.trimIndent()

        val blocks = splitMarkdownIntoBlocks(markdown)

        assertEquals(5, blocks.size)
        assertEquals("# Title", blocks[0].trim())
        assertEquals("Intro paragraph.", blocks[1].trim())
        assertEquals("![shot](https://example.invalid/shot.png)", blocks[2].trim())
        assertTrue(blocks[3].contains("val a = 1") && blocks[3].contains("val b = 2"))
        assertEquals("Outro paragraph.", blocks[4].trim())
    }

    @Test
    fun gives_each_image_paragraph_its_own_block() {
        val markdown =
            (1..30).joinToString("\n\n") { i ->
                "![shot $i](https://example.invalid/shot-$i.png)"
            }

        val blocks = splitMarkdownIntoBlocks(markdown)

        assertEquals(30, blocks.size)
        assertTrue(blocks.all { it.trim().startsWith("![shot ") })
    }
}
