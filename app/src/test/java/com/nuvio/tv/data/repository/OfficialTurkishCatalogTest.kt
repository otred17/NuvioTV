package com.nuvio.tv.data.repository

import org.junit.Assert.*
import org.junit.Test

class OfficialTurkishCatalogTest {
    @Test fun allOriginalEpisodesMapUniquelyAndBothIdsAgree() {
        val counts = listOf(33, 34, 25, 39)
        var n = 0
        for ((index, count) in counts.withIndex()) {
            val s = index + 1
            for (e in 1..count) {
                val imdb = OfficialTurkishCatalog.match("series", "tt7431994:$s:$e", s, e)
                assertEquals(++n, imdb?.absolute)
                assertEquals(imdb, OfficialTurkishCatalog.match("tv", "tmdb:74823:$s:$e", null, null))
            }
            assertNull(OfficialTurkishCatalog.match("series", "tt7431994", s, count + 1))
        }
        assertEquals(131, n)
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994", 0, 1))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994", 5, 1))
    }

    @Test fun rejectsWrongIdsConflictingCoordinatesAndUnverifiedLinks() {
        assertNull(OfficialTurkishCatalog.match("movie", "tt7431994:1:1", null, null))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431995:1:1", null, null))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994:2:1", 1, 1))
        assertNull(OfficialTurkishCatalog.match("series", "tmdb:74823:1:2", 1, 1))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994", 1, null))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994:99999999999:1", 1, 1))
        assertNull(OfficialTurkishCatalog.match("series", "tt7431994:1:4", null, null)?.exactShowTvUrl)
        assertFalse(OfficialTurkishCatalog.isWatchUrl("https://www.showtv.com.tr.example.org/"))
    }

    @Test fun verifiedEmbedOnlyForExactEpisode() {
        val first = requireNotNull(OfficialTurkishCatalog.match("series", "tt7431994:1:1", null, null))
        val third = requireNotNull(OfficialTurkishCatalog.match("series", "tmdb:74823:1:3", null, null))
        val other = requireNotNull(OfficialTurkishCatalog.match("series", "tt7431994:2:1", null, null))
        assertEquals("https://www.youtube.com/embed/v17q8aLduHE", OfficialTurkishCatalog.embeddedUrl(first))
        assertEquals("https://www.youtube.com/embed/lJ0wy9do0GY", OfficialTurkishCatalog.embeddedUrl(third))
        assertNull(OfficialTurkishCatalog.embeddedUrl(other))
        assertFalse(OfficialTurkishCatalog.isEmbeddedUrl("https://www.youtube.com.example.org/embed/v17q8aLduHE"))
        assertTrue(OfficialTurkishCatalog.isEmbeddedUrl(requireNotNull(OfficialTurkishCatalog.embeddedUrl(first))))
    }

    @Test fun exactOfficialLinksAtSeasonBoundaries() {
        val cases = listOf(Triple(1, 1, "44178"), Triple(1, 33, "59998"),
            Triple(2, 1, "63256"), Triple(2, 34, "78718"), Triple(3, 1, "83298"),
            Triple(4, 1, "89375"), Triple(4, 39, "96610"))
        cases.forEach { (s, e, pageId) ->
            val url = OfficialTurkishCatalog.match("series", "tt7431994", s, e)?.exactShowTvUrl
            assertTrue(url?.endsWith("/$pageId") == true)
            assertTrue(OfficialTurkishCatalog.isWatchUrl(requireNotNull(url)))
        }
    }
}
