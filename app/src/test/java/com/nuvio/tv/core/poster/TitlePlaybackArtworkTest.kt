package com.nuvio.tv.core.poster
import org.junit.Assert.*
import org.junit.Test

class TitlePlaybackArtworkTest {
    private val movie = TitleArtworkTarget("tmdb:123", "movie", "Example", "tt12345")
    private val episode = TitleArtworkTarget("tt12345:1:2", "series", "Example")
    @Test fun selectedTitleBackdropOverridesEveryPlaybackFallback() {
        val snapshot = TitleArtworkSnapshot(1, mapOf(
            artworkKey("series|tt12345", TitleArtworkSlot.BACKDROP) to "/selected.jpg",
            artworkKey("series|tt12345", TitleArtworkSlot.POSTER) to "/portrait.jpg"
        ))
        val details = snapshot.resolveTitlePlaybackArtwork(listOf(episode), "oldPoster", "oldBackdrop")
        val selectedEpisode = snapshot.resolveTitlePlaybackArtwork(listOf(episode), "episodeThumb", "differentBackdrop")
        assertEquals(details,selectedEpisode)
        assertEquals("https://image.tmdb.org/t/p/w1280/selected.jpg",selectedEpisode.backdrop)
        assertEquals("https://image.tmdb.org/t/p/w500/portrait.jpg",selectedEpisode.poster)
    }
    @Test fun noSelectionPreservesFallbackAndNeverCrossesMediaKind() {
        val snapshot=TitleArtworkSnapshot(1,mapOf(artworkKey("series|tt12345",TitleArtworkSlot.BACKDROP) to "/unrelated.jpg"))
        assertEquals(TitlePlaybackArtwork("poster","hero"),snapshot.resolveTitlePlaybackArtwork(listOf(movie),"poster","hero"))
        assertEquals(TitlePlaybackArtwork("poster","poster"),snapshot.resolveTitlePlaybackArtwork(listOf(movie),"poster",null))
    }
    @Test fun resolvedImdbAliasWinsForOpaqueRoute() {
        val snapshot=TitleArtworkSnapshot(1,mapOf(artworkKey("movie|tt12345",TitleArtworkSlot.BACKDROP) to "/chosen.jpg"))
        val raw=TitleArtworkTarget("addon:opaque","movie")
        assertEquals("https://image.tmdb.org/t/p/w1280/chosen.jpg",snapshot.resolveTitlePlaybackArtwork(listOf(movie,raw),"p","b").backdrop)
    }
}
