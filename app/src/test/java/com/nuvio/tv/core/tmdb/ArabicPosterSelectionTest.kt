package com.nuvio.tv.core.tmdb

import com.nuvio.tv.data.remote.api.TmdbImage
import com.nuvio.tv.data.remote.api.TmdbImagesResponse
import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArabicPosterSelectionTest {
    @Test
    fun `Arabic artwork wins over English and untagged artwork`() {
        val images = listOf(
            TmdbImage("/english.jpg", "en"),
            TmdbImage("/no-language.jpg", null),
            TmdbImage(null, "ar"),
            TmdbImage("/arabic.jpg", "ar")
        )
        assertEquals("/arabic.jpg", selectArabicPosterPath(images))
    }

    @Test
    fun `no Arabic artwork means caller keeps original poster`() {
        assertNull(selectArabicPosterPath(listOf(TmdbImage("/english.jpg", "en"))))
        assertNull(selectArabicPosterPath(emptyList()))
    }

    @Test
    fun `images response parses the actual posters field`() {
        val adapter = Moshi.Builder().build().adapter(TmdbImagesResponse::class.java)
        val body = adapter.fromJson("""{"posters":[{"file_path":"/ar.jpg","iso_639_1":"ar"}]}""")
        assertEquals("/ar.jpg", selectArabicPosterPath(body?.posters.orEmpty()))
    }

    @Test
    fun `unrecognized IDs do not fetch artwork for the wrong movie`() {
        assertEquals("tt1234567", arabicPosterLookupId("tt1234567:1:2", null))
        assertEquals("tmdb:123", arabicPosterLookupId("tmdb:123", null))
        assertEquals("tt9876543", arabicPosterLookupId("addon:123", "tt9876543"))
        assertNull(arabicPosterLookupId("123", null))
        assertNull(arabicPosterLookupId("addon:123", null))
    }

    @Test
    fun `explicit add-on identifiers are preferred over guessing opaque ids`() {
        assertEquals("tmdb:17", arabicPosterLookupId("addon:abc", null, 17))
        assertEquals("tt1234567", arabicPosterLookupId("imdb:tt1234567:1:2", null))
        assertEquals("tmdb:17", arabicPosterLookupId("tmdb:tv:17:1:2", null))
        assertNull(arabicPosterLookupId("tmdb:tv:17:1:2", null, mediaType = "movie"))
        assertNull(arabicPosterLookupId("17", null))
    }

    @Test
    fun `title fallback requires unique exact identity and matching work year`() {
        val old = com.nuvio.tv.data.remote.api.TmdbDiscoverResult(10, title = "Example", releaseDate = "1988-01-01")
        val exact = com.nuvio.tv.data.remote.api.TmdbDiscoverResult(11, title = "Example", releaseDate = "2025-01-01")
        val similar = com.nuvio.tv.data.remote.api.TmdbDiscoverResult(12, title = "Example Returns", releaseDate = "2025-01-01")
        assertEquals(11, exactPosterIdentity("example", 2025, "movie", listOf(old, exact, similar), 1))
        assertNull(exactPosterIdentity("example", 2024, "movie", listOf(old, exact), 1))
        assertNull(exactPosterIdentity("example", 2025, "movie", listOf(exact, exact.copy(id = 13)), 1))
        assertNull(exactPosterIdentity("example", 2025, "movie", listOf(exact), 2))
        assertNull(exactPosterIdentity("example", 2025, "tv", listOf(exact), 1))
        val original = com.nuvio.tv.data.remote.api.TmdbDiscoverResult(14, name = "العنوان", originalName = "Original", firstAirDate = "2025-03-02")
        assertEquals(14, exactPosterIdentity("Original", 2025, "tv", listOf(original), 1))
    }

    @Test
    fun `fallback year is explicit and contradictory dates are rejected`() {
        assertEquals(2017, arabicPosterYear("2017–2026", null))
        assertEquals(2025, arabicPosterYear(null, "2025-01-01"))
        assertNull(arabicPosterYear("2017", "2018-01-01"))
        assertNull(arabicPosterYear("Unknown", null))
    }

    @Test
    fun `add-on explicit ids are parsed without coercing invalid values`() {
        assertEquals(123, com.nuvio.tv.data.mapper.explicitPositiveTmdbId("tmdb:123"))
        assertEquals(123, com.nuvio.tv.data.mapper.explicitPositiveTmdbId(123.0))
        assertNull(com.nuvio.tv.data.mapper.explicitPositiveTmdbId(123.5))
        assertNull(com.nuvio.tv.data.mapper.explicitPositiveTmdbId("fake:123"))
        assertNull(com.nuvio.tv.data.mapper.explicitPositiveTmdbId(-1))
    }
}
