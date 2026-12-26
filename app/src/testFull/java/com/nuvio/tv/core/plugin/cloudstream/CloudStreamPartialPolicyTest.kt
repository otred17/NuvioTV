package com.nuvio.tv.core.plugin.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStreamPartialPolicyTest {
    @Test fun specialistPriorityKeepsEveryCompatibleProvider() {
        val all=listOf("general1","anime1","general2","anime2")
        assertEquals(listOf("anime1","anime2","general1","general2"),cloudStreamPriorityOrder(all){it.startsWith("anime")})
    }

    @Test fun firstLinkImmediateAndTrailingBurstNeverWaitsForProviderCompletion() {
        val gate=CloudStreamPartialGate()
        assertTrue(gate.immediate(1))
        gate.markPublished(1)
        assertTrue(gate.requestFlush())
        assertTrue(!gate.requestFlush())
        gate.flushStarted()
        gate.markPublished(7)
        assertEquals(7,gate.publishedCount)
        assertTrue(gate.requestFlush())
        assertEquals(120L,CLOUDSTREAM_PARTIAL_DELAY_MS)
    }

    @Test fun burstOf150LinksSchedulesOnlyOnePendingFlush() {
        val gate=CloudStreamPartialGate()
        gate.markPublished(1)
        val pending=(2..150).count { gate.requestFlush() }
        assertEquals(1,pending)
        gate.flushStarted()
        gate.markPublished(150)
        assertEquals(150,gate.publishedCount)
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
    @Test fun firstResultArrivesBeforeSyntheticProviderFinishes() {
        val replay = CloudStreamPartialReplay<Int>()
        val gate = CloudStreamPartialGate()
        val start = System.nanoTime()
        var first = 0L
        val stop = replay.subscribe { if (first == 0L) first = System.nanoTime() }
        try {
            assertTrue(gate.immediate(1))
            replay.publish(1)
            gate.markPublished(1)
            Thread.sleep(150) // Simulated remaining provider work, not network latency.
            replay.publish(2)
            val complete = System.nanoTime()
            assertTrue(first in start..complete)
            assertTrue(complete - first >= 100_000_000)
            println("Synthetic replay: first=${(first-start)/1_000_000}ms, complete=${(complete-start)/1_000_000}ms")
        } finally { stop() }
    }
}
