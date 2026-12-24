package com.nuvio.tv.core.plugin.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStreamPartialPolicyTest {
    @Test fun earlyLinksAppearBeforeProviderCompletion() {
        val arrivals = listOf(2, 4, 7, 10, 20, 30, 40, 50)
        val old = arrivals.filterIndexed { i, _ -> i == 0 }
        val improved = arrivals.filterIndexed { i, _ -> shouldPublishCloudStreamPartial(i + 1) }
        assertEquals(listOf(2), old)
        assertEquals(listOf(2, 4, 7, 50), improved)
        // At seven seconds, three links are visible instead of one.
        assertEquals(3, improved.count { it <= 7 })
        assertEquals(1, old.count { it <= 7 })
    }
    @Test fun manyLinksDoNotCauseUnboundedUiUpdates() {
        val updates = (1..150).filter(::shouldPublishCloudStreamPartial)
        assertEquals(listOf(1, 2, 3, 8), updates.take(4))
        assertTrue(updates.size <= 22)
    }
    @Test fun foregroundReceivesAlreadyFoundLinksFromPrefetch() {
        val replay = CloudStreamPartialReplay<List<String>>()
        replay.publish(listOf("first"))
        val seen = mutableListOf<List<String>>()
        val stop = replay.subscribe { seen.add(it) }
        assertEquals(listOf(listOf("first")), seen)
        replay.publish(listOf("first", "second"))
        assertEquals(listOf("first", "second"), seen.last())
        stop()
        replay.publish(listOf("first", "second", "third"))
        assertEquals(2, seen.size)
    }

    @Test fun collectorsAreIndependentAndLateJoinerGetsLatestSnapshot() {
        val replay = CloudStreamPartialReplay<Int>()
        val first = mutableListOf<Int>()
        val second = mutableListOf<Int>()
        val closeFirst = replay.subscribe { first.add(it) }
        replay.publish(1)
        replay.publish(2)
        val closeSecond = replay.subscribe { second.add(it) }
        closeFirst()
        replay.publish(3)
        closeSecond()
        assertEquals(listOf(1, 2), first)
        assertEquals(listOf(2, 3), second)
    }
    @Test fun parallelLimitRespectsWeakDevices() {
        assertEquals(4, cloudStreamParallelism(true, 8192, 512, 8))
        assertEquals(4, cloudStreamParallelism(false, 1024, 128, 4))
        assertEquals(4, cloudStreamParallelism(false, 8192, 512, 2))
        assertEquals(4, cloudStreamParallelism(false, 0, 0, 4))
        assertEquals(6, cloudStreamParallelism(false, 2048, 256, 4))
        assertEquals(8, cloudStreamParallelism(false, 3072, 256, 4))
        assertEquals(10, cloudStreamParallelism(false, 4096, 256, 4))
        assertEquals(10, cloudStreamParallelism(false, 8192, 512, 8))
    }
    @Test fun routeDistinguishesAnimeTurkishAndOrdinaryWorks() {
        val anime = cloudStreamRoute("tv", CloudStreamCatalog(listOf("Example"), 2025, emptyList(), "ja", setOf(16)))
        val turkish = cloudStreamRoute("tv", CloudStreamCatalog(listOf("Example"), 2025, emptyList(), "tr", setOf(18)))
        val japaneseDrama = cloudStreamRoute("tv", CloudStreamCatalog(listOf("Example"), 2025, emptyList(), "ja", setOf(18)))
        val animation = cloudStreamRoute("movie", CloudStreamCatalog(listOf("Example"), 2025, emptyList(), "en", setOf(16)))
        val animeProfile = CloudStreamProviderProfile(setOf("Anime", "OVA"), "ar")
        val turkishProfile = CloudStreamProviderProfile(setOf("TvSeries"), "tr")
        assertTrue(anime.anime == true)
        assertTrue(cloudStreamSpecialist(anime, "Example", "", animeProfile))
        assertTrue(!cloudStreamSpecialist(anime, "General", "", CloudStreamProviderProfile(setOf("Anime", "Movie", "TvSeries"), "ar")))
        assertTrue(!cloudStreamRouteCompatible(japaneseDrama, animeProfile.types))
        assertTrue(turkish.turkish)
        assertTrue(cloudStreamSpecialist(turkish, "Example", "", turkishProfile))
        assertTrue(cloudStreamSpecialist(turkish, "Example", "مسلسلات تركية", null))
        assertTrue(!cloudStreamSpecialist(turkish, "General", "", null))
        assertTrue(animation.anime == null)
        assertTrue(cloudStreamRouteCompatible(animation, setOf("AnimeMovie", "Movie")))
        assertTrue(cloudStreamRouteCompatible(cloudStreamRoute("tv", null), setOf("Anime")))
    }
}
