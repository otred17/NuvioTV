package com.nuvio.tv.core.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class PublicMetadataChunksTest {
    @Test
    fun `long biographies preserve every character and bound requests`() {
        val biography = ("A long public biography. Another sentence.\n\n").repeat(140)
        val chunks = splitPublicMetadata(biography)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= MAX_TRANSLATION_REQUEST_LENGTH })
        assertEquals(biography, chunks.joinToString(""))
        assertTrue(AutoTranslator.isTranslatable(biography))
    }

    @Test
    fun `normal biographies stay in one request`() {
        val bio = "Toshiki Inoue is a Japanese screenwriter."
        assertEquals(listOf(bio), splitPublicMetadata(bio))
    }

    @Test
    fun `unbroken Unicode text does not split surrogate pairs`() {
        val text = "🙂".repeat(13)
        val chunks = splitPublicMetadata(text, 5)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 5 && !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
    }

    @Test
    fun `technical strings and very large inputs are still excluded`() {
        assertFalse(AutoTranslator.isTranslatable("Biography with https://example.org/ " + "text ".repeat(500)))
        assertFalse(AutoTranslator.isTranslatable("word ".repeat(5000)))
    }
}
