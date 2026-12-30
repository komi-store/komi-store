package zed.rainxch.details.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslationChunksTest {
    @Test
    fun a_paragraph_at_the_provider_limit_does_not_send_an_empty_request() {
        val text = "x".repeat(2000)
        assertEquals(listOf(text to ""), chunkText(text, 2000))
    }

    @Test
    fun oversized_paragraphs_keep_their_boundary_with_the_next_section() {
        val text = "x".repeat(2001) + "\n\n## Next section\n\nMore"
        val chunks = chunkText(text, 2000)
        assertEquals(text, chunks.joinToString("") { (body, separator) -> body + separator })
        assertTrue(chunks.all { (body) -> body.length in 1..2000 })
    }

    @Test
    fun hard_breaks_keep_unicode_and_protected_urls_intact() {
        val marker = "⟦TR_12_END⟧"
        for (token in listOf("🚀", marker, "\r\n")) {
            for (i in 1 until token.length) {
                val text = "a".repeat(32 - i) + token + "b".repeat(40)
                val chunks = chunkText(text, 32)
                assertEquals(text, chunks.joinToString("") { (body, separator) -> body + separator })
                assertTrue(chunks.all { (body) -> body.length in 1..32 })
                assertFalse(chunks.any { (body) -> body.last().isHighSurrogate() || body.endsWith('\r') })
                if (token == marker) assertTrue(chunks.any { (body) -> marker in body })
            }
        }
    }

    @Test
    fun prefer_paragraph_then_line_boundaries_when_available() {
        assertEquals(listOf("abc" to "\n\n", "de\nfghi" to ""), chunkText("abc\n\nde\nfghi", 9))
        assertEquals(listOf("abcd" to "\n", "efghi" to ""), chunkText("abcd\nefghi", 6))
        assertEquals(listOf("abc" to "\r\n\r\n", "de\nfghi" to ""), chunkText("abc\r\n\r\nde\nfghi", 11))
        assertTrue(chunkText("", 2000).isEmpty())
    }
}
