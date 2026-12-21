package com.nuvio.tv.core.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoTranslatorTest {
    @Test
    fun `public metadata in several scripts can be translated`() {
        listOf("The story", "日本の映画", "한국 드라마", "Сериал", "فيلم The story").forEach {
            assertTrue(it, AutoTranslator.isTranslatable(it))
        }
    }

    @Test
    fun `Arabic and technical resources are not sent for translation`() {
        listOf("مرحبا بالعالم", "2026", "https://example.org/movie",
            "user@example.org", "API_KEY=abc123", "tt1234567", "my-plugin.cs3", "CloudStream",
            "HDR10+", "HDMI").forEach {
            assertFalse(it, AutoTranslator.isTranslatable(it))
        }
    }
}
