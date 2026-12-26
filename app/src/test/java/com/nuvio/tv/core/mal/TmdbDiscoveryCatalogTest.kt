package com.nuvio.tv.core.mal

import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TmdbDiscoveryCatalogTest {
    @Test fun dailyTrendingKeepsProviderOrderAndExcludesAnimeFromTopTen() {
        val entries = listOf(
            TmdbDiscoverResult(id = 99, title = "Anime", genreIds = listOf(16), originalLanguage = "ja"),
            TmdbDiscoverResult(id = 40, title = "Western animation", genreIds = listOf(16), originalLanguage = "en"),
            TmdbDiscoverResult(id = 60, title = "Japanese live action", genreIds = listOf(18), originalLanguage = "ja"),
            TmdbDiscoverResult(id = 40, title = "Duplicate"),
            TmdbDiscoverResult(id = 2, title = "Third")
        ) + (100..120).map { TmdbDiscoverResult(id = it, title = "Title $it") }
        val items = discoveryPreviews(entries, TmdbDiscoveryList.TRENDING_MOVIES)
        assertEquals(10, items.size)
        assertEquals(listOf("tmdb:40", "tmdb:60", "tmdb:2"), items.take(3).map { it.id })
        assertTrue(items.all { it.imdbRating == null })
        assertTrue(isRankedDiscoveryCatalog(TmdbDiscoveryList.TRENDING_SERIES.catalogId))
        assertFalse(isRankedDiscoveryCatalog(TmdbDiscoveryList.TOP_SERIES.catalogId))
        assertTrue(isRankedDiscoveryCatalog(MAL_SEASONAL_TOP_SERIES))
        assertTrue(isRankedDiscoveryCatalog(MAL_SEASONAL_TOP_MOVIES))
        assertFalse(isRankedDiscoveryCatalog(MAL_SEASONAL))
    }

    @Test fun newlyAddedDiscoveryCatalogsPrecedeExistingOrderOnce() {
        val movies = TMDB_DISCOVERY_ID + "_movie_tmdb_trending_movies"
        val shows = TMDB_DISCOVERY_ID + "_series_tmdb_trending_series"
        assertEquals(listOf(movies, shows, "existing2", "existing1"), prioritizeNewDiscoveryRows(
            listOf(movies, shows, "existing1", "existing2"), listOf("existing2", "existing1")
        ))
        assertEquals(listOf("existing2", shows, movies, "existing1"), prioritizeNewDiscoveryRows(
            listOf(movies, shows, "existing1", "existing2"), listOf("existing2", shows, movies)
        ))
    }
}
