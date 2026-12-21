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
}
