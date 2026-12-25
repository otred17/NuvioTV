package com.nuvio.tv.core.poster

import com.nuvio.tv.data.remote.api.TmdbImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkGalleryFilterTest {
    private fun pixel(x: Int, y: Int): Int =
        ((x * 21 + y * 9) % 240 + 8 shl 16) or
            ((x * 11 + y * 21) % 238 + 9 shl 8) or ((x * 17 + y * 15) % 240 + 8)

    private fun art() = IntArray(ARTWORK_GRID * ARTWORK_GRID) { i ->
        pixel(i % ARTWORK_GRID, i / ARTWORK_GRID)
    }

    private fun localization(original: IntArray): IntArray =
        original.copyOf().apply {
            // Localized words cover the bottom two rows of the same design.
            for (i in size - ARTWORK_GRID * 2 until size) this[i] = 0xf0e7da
        }

    @Test fun languagePreferenceAndExactPathDuplicates() {
        val ordered = artworkChoices(listOf(
            TmdbImage("/same.jpg", "fr"),
            TmdbImage("/foreign.jpg", "ko"),
            TmdbImage("/untitled.jpg"),
            TmdbImage("/original.jpg", "ja"),
            TmdbImage("/same.jpg", "AR"),
            TmdbImage("/english.jpg", "en")
        ), originalLanguage = "ja")
        assertEquals(listOf("/same.jpg", "/english.jpg", "/original.jpg", "/untitled.jpg", "/foreign.jpg"),
            ordered.map { it.path })
        assertEquals("ar", ordered.first().language)
    }

    @Test fun recognizesSharedDesignDespiteLocalizedWords() {
        val original = art()
        assertTrue(sameArtwork(ArtworkVisualFingerprint(original), ArtworkVisualFingerprint(localization(original))))
    }

    @Test fun differentlyComposedArtworkWithSamePaletteStaysVisible() {
        val original = art()
        val rearranged = original.reversedArray()
        assertFalse(sameArtwork(ArtworkVisualFingerprint(original), ArtworkVisualFingerprint(rearranged)))
    }

    @Test fun removesLocalizedDuplicatesButKeepsDistinctForeignArtAndUnknowns() {
        val original = art()
        val choices = listOf(
            TitleArtworkChoice("/arabic.jpg", "ar"),
            TitleArtworkChoice("/english.jpg", "en"),
            TitleArtworkChoice("/same-jp.jpg", "ja"),
            TitleArtworkChoice("/distinct-jp.jpg", "ja"),
            TitleArtworkChoice("/unavailable.jpg", "fr")
        )
        val signatures = mapOf(
            "/arabic.jpg" to ArtworkVisualFingerprint(original),
            "/english.jpg" to ArtworkVisualFingerprint(localization(original)),
            "/same-jp.jpg" to ArtworkVisualFingerprint(original.copyOf()),
            "/distinct-jp.jpg" to ArtworkVisualFingerprint(original.reversedArray())
        )
        assertEquals(listOf("/arabic.jpg", "/distinct-jp.jpg", "/unavailable.jpg"),
            uniqueArtworkChoices(choices, signatures, emptySet()).map { it.path })
        // Existing account selections cannot vanish because a preferred-language
        // candidate happens to have the same scene.
        assertEquals(listOf("/same-jp.jpg", "/distinct-jp.jpg", "/unavailable.jpg"),
            uniqueArtworkChoices(choices, signatures, setOf("/same-jp.jpg")).map { it.path })
        assertEquals(listOf("/arabic.jpg", "/same-jp.jpg", "/distinct-jp.jpg", "/unavailable.jpg"),
            uniqueArtworkChoices(choices, signatures, setOf("/arabic.jpg", "/same-jp.jpg")).map { it.path })
    }
}
