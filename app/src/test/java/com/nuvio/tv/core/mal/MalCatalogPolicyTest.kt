package com.nuvio.tv.core.mal

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MalCatalogPolicyTest {
    private val node = MalAnimeNode(
        id = 10, title = "Example: Anime", alternativeTitles = MalTitles(en = "Sample Anime"),
        startDate = "2020-04-03", mediaType = "tv"
    )

    private fun candidate(
        id: Int, year: Int = 2020, genres: List<Int> = listOf(16), language: String = "ja",
        name: String = "Sample anime"
    ) = MalTmdbCandidate(
        id = id, name = name, firstAirDate = year.toString() + "-04-03",
        genreIds = genres, originalLanguage = language,
        originCountry = if (language == "ja") listOf("JP") else listOf("US")
    )

    @Test fun verifiedMalLayoutPreservesPlaybackCoordinates() {
        val videos = listOf(
            com.nuvio.tv.domain.model.Video("tt1:1:1", "A", null, null, season = 1, episode = 1, overview = null),
            com.nuvio.tv.domain.model.Video("tt1:2:1", "B", null, null, season = 2, episode = 1, overview = null)
        )
        val meta = com.nuvio.tv.domain.model.Meta(
            id = "tt1", type = ContentType.SERIES, name = "Anime", poster = null, posterShape = PosterShape.POSTER,
            background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
            genres = listOf("Anime"), runtime = null, director = emptyList(), cast = emptyList(),
            videos = videos, country = "JP", awards = null, language = "ja", links = emptyList()
        )
        val layout = applyVerifiedMalLayout(meta, 2, listOf(videos[0].id to 1, videos[1].id to 2))
        assertEquals(2, layout.malEpisodeCount)
        assertEquals(listOf(1, 2), layout.videos.map { it.displayEpisode })
        assertEquals(videos, layout.videos.map { it.copy(displayEpisode = null) })
        assertEquals(meta, applyVerifiedMalLayout(meta, 2, listOf(videos[0].id to 1, videos[1].id to 1)))
        assertEquals(meta, applyVerifiedMalLayout(meta, 3, listOf(videos[0].id to 1, videos[1].id to 2)))
    }

    @Test fun requiresExactAliasYearAndAnimationWithoutGuessing() {
        val match = candidate(1)
        val oldShow = candidate(2, year = 2019)
        val liveAction = candidate(3, genres = listOf(18))
        val westernAnimation = candidate(4, language = "en")
        val differentSeason = candidate(5, name = "Sample Anime Season 2")
        assertEquals(match, selectAnimeTmdbMatch(node, listOf(oldShow, liveAction, westernAnimation, differentSeason, match)))
        assertNull(selectAnimeTmdbMatch(node.copy(startDate = null), listOf(match)))
        assertNull(selectAnimeTmdbMatch(node.copy(mediaType = "movie"), listOf(match)))
        assertNull(selectAnimeTmdbMatch(node, listOf(match, candidate(6))))
    }

    private fun preview(country: String, genres: List<String>, type: String = "series") = MetaPreview(
        id = "tmdb:1", type = ContentType.fromString(type), rawType = type,
        name = "Example", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null,
        imdbRating = null, genres = genres, country = country
    )

    @Test fun retainsWesternAnimationAndJapaneseLiveAction() {
        assertFalse(isKnownAnime(preview("United States", listOf("Animation"), "movie")))
        assertFalse(isKnownAnime(preview("Japan", listOf("Drama"))))
        assertFalse(isKnownAnime(preview("", listOf("Animation"))))
        assertTrue(isKnownAnime(preview("Japan", listOf("Animation"))))
        assertTrue(isKnownAnime(preview("اليابان", listOf("رسوم متحركة"))))
        assertTrue(isKnownAnime(preview("", listOf("أنمي"))))
        assertTrue(isTmdbCatalog("com.example.tmdb", "Catalogs"))
        assertFalse(isTmdbCatalog("com.example.other", "Other"))
    }

    @Test fun homeRowsRequireConfiguredOfficialClientAndSearchNeverAppearsOnHome() {
        fun addon(settings: MalSettings) = malCatalogAddon(
            settings, "Top", "Airing", "Movies", "TV search", "Movie search"
        )
        assertNull(addon(MalSettings()))
        assertNull(addon(MalSettings(enabled = true)))
        assertNull(malFallbackAddon(MalSettings(), "TMDB", "Series", "Movies"))
        val fallback = malFallbackAddon(MalSettings(enabled = true), "TMDB", "Series", "Movies")!!
        assertTrue(isAnimeFallbackCatalog(fallback.id, fallback.baseUrl))
        assertFalse(isMalCatalog(fallback.id, fallback.baseUrl))
        assertTrue(isVirtualAnimeCatalogBase(fallback.baseUrl))
        assertTrue(isVirtualAnimeCatalogBase(MAL_ADDON_BASE))
        assertFalse(isVirtualAnimeCatalogBase(MAL_API_BASE))
        assertNull(malFallbackAddon(MalSettings(enabled = true, clientId = "configured"), "TMDB", "Series", "Movies"))
        val configured = addon(MalSettings(enabled = true, clientId = "user-supplied-id", airing = false))!!
        assertTrue(isMalCatalog(configured.id, configured.baseUrl))
        assertFalse(isMalCatalog("untrusted", configured.baseUrl))
        assertEquals(setOf(MAL_TOP_SERIES, MAL_MOVIES, MAL_POPULAR, MAL_FAVORITE), configured.catalogs.filter { it.showInHome }.map { it.id }.toSet())
        assertEquals(setOf(MAL_SEARCH_SERIES, MAL_SEARCH_MOVIES),
            configured.catalogs.filter { it.isSearchOnlyCatalog() }.map { it.id }.toSet())
        assertEquals(
            listOf(MAL_SEASONAL_TOP_SERIES, MAL_SEASONAL_TOP_MOVIES, MAL_SEASONAL, MAL_AIRING, MAL_TOP_SERIES, MAL_MOVIES, MAL_POPULAR, MAL_FAVORITE),
            addon(MalSettings(enabled = true, clientId = "configured"))!!.catalogs.filter { it.showInHome }.map { it.id }
        )
        assertTrue(configured.resources.isEmpty()) // never registered as scraper/metadata provider
    }
    @Test fun animeIdentityWorksWithoutLocalizedGenreTags() {
        val unclassified = preview("", emptyList())
        for (id in listOf("mal:1", "kitsu:2", "anilist:3")) {
            assertTrue(isKnownAnime(unclassified.copy(id = id)))
        }
        assertFalse(isKnownAnime(unclassified.copy(id = "tmdb:1")))
    }
}
