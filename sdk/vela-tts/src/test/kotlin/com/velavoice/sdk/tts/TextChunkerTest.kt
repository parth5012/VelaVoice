package com.velavoice.sdk.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {

    @Test
    fun `blank text produces no chunks`() {
        assertEquals(emptyList<String>(), TextChunker.chunk(""))
        assertEquals(emptyList<String>(), TextChunker.chunk("   \n\n \t "))
    }

    @Test
    fun `short text is one chunk`() {
        assertEquals(listOf("Hello world."), TextChunker.chunk("Hello world."))
    }

    @Test
    fun `line structure is preserved inside a chunk`() {
        val chunks = TextChunker.chunk("First line\nSecond line")
        assertEquals(1, chunks.size)
        assertEquals("First line\nSecond line", chunks[0])
    }

    @Test
    fun `blank lines start a new chunk`() {
        val chunks = TextChunker.chunk("Paragraph one.\n\nParagraph two.")
        assertEquals(listOf("Paragraph one.", "Paragraph two."), chunks)
    }

    @Test
    fun `every chunk respects the cap`() {
        val text = (1..200).joinToString("\n") { "Line $it with some words to make it longer." }
        val chunks = TextChunker.chunk(text, maxChars = 80)
        assertTrue(chunks.isNotEmpty())
        chunks.forEach { assertTrue("chunk too long: ${it.length}", it.length <= 80) }
    }

    @Test
    fun `no content is dropped when splitting`() {
        val text = (1..50).joinToString("\n") { "Sentence number $it." }
        val chunks = TextChunker.chunk(text, maxChars = 60)
        val joined = chunks.joinToString(" ")
        (1..50).forEach { assertTrue("missing sentence $it", joined.contains("Sentence number $it.")) }
    }

    @Test
    fun `oversized unbroken token is hard split`() {
        val token = "x".repeat(25)
        val chunks = TextChunker.chunk(token, maxChars = 10)
        assertEquals(listOf("x".repeat(10), "x".repeat(10), "x".repeat(5)), chunks)
    }

    @Test
    fun `oversized sentence splits on a word boundary`() {
        val text = "alpha beta gamma delta epsilon zeta eta theta"
        val chunks = TextChunker.chunk(text, maxChars = 20)
        assertTrue(chunks.isNotEmpty())
        chunks.forEach {
            assertTrue(it.length <= 20)
            assertTrue("split inside a word: '$it'", !it.startsWith(" ") && !it.endsWith(" "))
        }
    }
}
