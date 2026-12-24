package com.nuvio.tv.core.plugin.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CloudStreamCatalogMatcherTest {
    private val seasons = listOf(
        CloudStreamSeason(0, 9, 2013, "Specials"),
        CloudStreamSeason(1, 25, 2013, "Season 1"),
        CloudStreamSeason(2, 12, 2017, "Season 2"),
        CloudStreamSeason(3, 22, 2018, "Season 3"),
        CloudStreamSeason(4, 30, 2020, "The Final Season")
    )
    private val catalog = CloudStreamCatalog(
        listOf("Attack on Titan", "هجوم العمالقة", "進撃の巨人", "Shingeki no Kyojin"),
        2013, seasons
    )
    private fun title(name: String, season: Int = 3, year: Int? = null) =
        CloudStreamCatalogMatcher.matchTitle(name, year, catalog, season, false)
    private fun entries(season: Int?, range: IntRange) = range.map { CloudStreamEpisode(season, it) }
    private fun index(rows: List<CloudStreamEpisode>, season: Int?, episode: Int,
                      scope: CloudStreamScope = CloudStreamScope(), metadata: List<CloudStreamSeason> = seasons) =
        CloudStreamCatalogMatcher.episodeIndex(rows, season, episode, metadata, scope)

    @Test fun multilingualTitlesAndExplicitSeason() {
        assertEquals(3, title("Attack on Titan Season 3")?.scope?.season)
        assertEquals(3, title("هجوم العمالقة الموسم الثالث")?.scope?.season)
        assertEquals(3, title("هجوم العمالقة الموسم ٣")?.scope?.season)
        assertEquals(3, title("進撃の巨人 第3期")?.scope?.season)
        assertEquals(3, title("Shingeki no Kyojin 3rd Season")?.scope?.season)
        assertNotNull(title("هجوم العمالقة مترجم"))
        assertNull(title("Attack on Titan Season 1"))
        assertNull(title("هجوم العمالقة الموسم الثاني"))
        assertNull(title("Attack on Titan Junior High"))
        assertNull(title("Attack on Titan", year = 2023))
        assertEquals(4, title("Attack on Titan The Final Season", 4)?.scope?.season)
        assertNull(title("Attack on Titan The Final Season", 3))
        assertEquals(2, title("Attack on Titan Season 3 Part 2")?.scope?.part)
        assertNull(title("Attack on Titan Part 2"))
    }

    @Test fun noFallbackToFirstSeasonWhenThirdSeasonRequested() {
        assertNull(index(entries(1, 1..25), 3, 22))
        assertNull(index(entries(null, 1..25), 3, 22))
        assertNull(index(entries(null, 1..22), 3, 22, metadata = emptyList()))
        val explicit = entries(1, 1..25) + entries(2, 1..12) + entries(3, 1..22)
        assertEquals(58, index(explicit, 3, 22))
        assertEquals(58, index(explicit, null, 59))
    }

    @Test fun absoluteNumberRequiresEveryPreviousSeasonAndExcludesSpecials() {
        assertEquals(59, CloudStreamCatalogMatcher.absoluteNumber(3, 22, seasons))
        assertEquals(3 to 22, CloudStreamCatalogMatcher.relativeNumber(59, seasons))
        assertNull(CloudStreamCatalogMatcher.absoluteNumber(3, 22, seasons.filterNot { it.number == 2 }))
        assertEquals(58, index(entries(null, 1..59), 3, 22))
        assertEquals(58, index(entries(1, 1..59), 3, 22))
        assertNull(index(entries(null, 1..58), 3, 22))
        assertNull(index(entries(null, 1..59).filterNot { it.number == 15 }, 3, 22))
        assertEquals(21, index(entries(3, 38..59), 3, 22))
        assertEquals(0, index(entries(0, 1..9), 0, 1))
    }

    @Test fun onlyVerifiedSeasonSpecificCatalogMayUseResetNumbers() {
        assertEquals(21, index(entries(1, 1..22), 3, 22, CloudStreamScope(3)))
        assertEquals(9, index(entries(null, 13..22), 3, 22, CloudStreamScope(3, 2)))
        assertNull(index(entries(null, 1..10), 3, 2, CloudStreamScope(3, 2)))
        assertNull(index(entries(3, 1..10), 3, 2, CloudStreamScope(3, 2)))
        assertNull(index(entries(1, 1..22), 3, 22, CloudStreamScope(2)))
        assertNull(index(entries(null, 1..59) + CloudStreamEpisode(null, 59), 3, 22))
    }

    @Test fun splitPartResetUsesUniqueOfficialEpisodeTitleOnly() {
        val names = mapOf(1 to listOf("Smoke Signal"), 22 to listOf("The Other Side of the Wall", "الجانب الآخر من الجدار"))
        assertEquals(1, CloudStreamCatalogMatcher.episodeTitleIndex(
            listOf("Episode 1", "الجانب الآخر من الجدار"), 22, names))
        assertNull(CloudStreamCatalogMatcher.episodeTitleIndex(listOf("Episode 1", "Episode 2"), 22, names))
        assertNull(CloudStreamCatalogMatcher.episodeTitleIndex(
            listOf("The Other Side of the Wall"), 22, names + (9 to listOf("The Other Side of the Wall"))))
        assertNull(CloudStreamCatalogMatcher.episodeTitleIndex(
            listOf("The Other Side of the Wall", "The Other Side of the Wall"), 22, names))
    }

    @Test fun moviePartInAuthoritativeNameIsNotASeason() {
        val movie = CloudStreamCatalog(listOf("Example Part 2"), 2024, emptyList())
        assertNotNull(CloudStreamCatalogMatcher.matchTitle("Example Part 2", 2024, movie, null, true))
        assertNull(CloudStreamCatalogMatcher.matchTitle("Example Part 1", 2024, movie, null, true))
    }

    @Test fun narutoOriginalFirstEpisodeDoesNotSelectShippuden() {
        val original = CloudStreamCatalog(listOf("Naruto", "ناروتو"), 2002,
            listOf(CloudStreamSeason(1, 35, 2002, null)))
        assertNotNull(CloudStreamCatalogMatcher.matchTitle("Naruto - ناروتو مترجم", 2002, original, 1, false))
        assertNull(CloudStreamCatalogMatcher.matchTitle("Naruto Shippuden", null, original, 1, false))
        assertNull(CloudStreamCatalogMatcher.matchTitle("Naruto", 2007, original, 1, false))
        assertEquals(219, CloudStreamCatalogMatcher.episodeIndex(
            (220 downTo 1).map { CloudStreamEpisode(null, it) }, 1, 1, original.seasons, CloudStreamScope()))
    }
}
