package com.nuvio.tv.core.plugin.cloudstream

import org.junit.Assert.*
import org.junit.Test

class TurkishCatalogMatchingTest {
    private val seasons = listOf(33, 34, 25, 39).mapIndexed { index, count ->
        CloudStreamSeason(index + 1, count, 2017 + index, "Season ${index + 1}")
    }
    private val titles = listOf("The Pit", "الحفرة", "Çukur", "Cukur")
    private val catalog = CloudStreamCatalog(titles, 2017, seasons, "tr",
        originalTitle = "Çukur")

    @Test fun prefersProviderLanguageWithoutDroppingFallbacks() {
        assertEquals(listOf("Çukur", "The Pit", "الحفرة", "Cukur"), cloudStreamSearchTitles(catalog, titles, "tr-TR"))
        assertEquals(listOf("الحفرة", "The Pit", "Çukur", "Cukur"), cloudStreamSearchTitles(catalog, titles, "ar"))
        assertEquals(titles, cloudStreamSearchTitles(catalog, titles, "en"))
        assertEquals(titles, cloudStreamSearchTitles(catalog.copy(originalLanguage = "ja"), titles, "tr"))
    }

    @Test fun turkishSeasonNamesAndAccentsStillRequireExactWork() {
        fun match(value: String, c: CloudStreamCatalog = catalog) =
            CloudStreamCatalogMatcher.matchTitle(value, null, c, 2, false)
        assertEquals(2, match("Çukur 2. Sezon")?.scope?.season)
        assertEquals(2, match("Cukur Sezon 2", catalog.copy(titles = listOf("Çukur")))?.scope?.season)
        assertEquals(2, match("الحفرة الموسم 2")?.scope?.season)
        assertNull(match("Çukur 3. Sezon"))
        assertNull(match("Çukur 2. Sezon 3. Sezon"))
        assertNull(match("Çukur Yeni"))
        assertNull(match("Cukur 2. Sezon", catalog.copy(titles = listOf("Çukur"), originalLanguage = "en")))
    }

    @Test fun broadcastNumberingNotSplitEpisodeNumbering() {
        val entries = (1..131).map { CloudStreamEpisode(null, it) }
        assertEquals(33, CloudStreamCatalogMatcher.episodeIndex(entries, 2, 1, seasons))
        assertEquals(67, CloudStreamCatalogMatcher.episodeIndex(entries, 3, 1, seasons))
        assertEquals(92, CloudStreamCatalogMatcher.episodeIndex(entries, 4, 1, seasons))
        assertNull(CloudStreamCatalogMatcher.episodeIndex((1..427).map { CloudStreamEpisode(null, it) }, 2, 1, seasons, maxBroadcastEpisodes = 131))
        assertNull(CloudStreamCatalogMatcher.episodeIndex((1..33).map { CloudStreamEpisode(null, it) }, 2, 1, seasons))
    }
    @Test fun rejectsOversizedSeasonTaggedAndScopedRegionalEdits() {
        val split = listOf(33, 34, 75).flatMapIndexed { i, count ->
            (1..count).map { CloudStreamEpisode(i + 1, it) }
        }
        assertNull(CloudStreamCatalogMatcher.episodeIndex(split, 1, 1, seasons, maxBroadcastEpisodes = 131))
        val scoped = (1..132).map { CloudStreamEpisode(2, it) }
        assertNull(CloudStreamCatalogMatcher.episodeIndex(scoped, 2, 1, seasons, CloudStreamScope(2), 131))
        val original = seasons.flatMap { s -> (1..s.count!!).map { CloudStreamEpisode(s.number, it) } }
        assertEquals(33, CloudStreamCatalogMatcher.episodeIndex(original, 2, 1, seasons, maxBroadcastEpisodes = 131))
    }

    @Test fun originalTitleFirstCutsSyntheticLookupAttemptsWithoutRemovingAliases() {
        val reordered = cloudStreamSearchTitles(catalog, titles, "tr")
        fun attempts(queries: List<String>) = queries.indexOfFirst { it == "Çukur" } + 1
        assertEquals(3, attempts(titles))
        assertEquals(1, attempts(reordered))
        assertEquals(titles.toSet(), reordered.toSet())
        println("Synthetic exact-original lookup: 3 sequential requests -> 1 (no live network timing)")
    }
}
