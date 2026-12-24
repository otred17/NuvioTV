package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamQualityOrderingTest {
    private fun stream(name: String, quality: String?) = Stream(
        name = name, title = null, description = null, url = null, ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
        addonName = name, addonLogo = null, quality = quality
    )

    @Test fun descendingAcrossProvidersAndStableTies() {
        val low = stream("low", "720p")
        val first = stream("first", "1080p")
        val second = stream("second", "1080")
        val unknown = stream("unknown", null)
        val top = stream("top", "4K")
        assertEquals(listOf(top, first, second, low, unknown),
            sortStreamsByQuality(listOf(low, first, unknown, top, second)))
    }

    @Test fun explicitTorrentSeedsBreakQualityTies() {
        val scarce = stream("a", "4K").copy(infoHash = "a".repeat(40), description = "👤 1")
        val available = stream("b", "4K").copy(infoHash = "b".repeat(40), description = "Seeders: 47")
        val lower = stream("c", "1080p").copy(infoHash = "c".repeat(40), description = "Seeders: 99")
        assertEquals(listOf(available, scarce, lower), sortStreamsByQuality(listOf(scarce, lower, available)))
    }

    @Test fun laterSnapshotUsesMeasuredRank() {
        val low = stream("low", "720p")
        val detected = stream("test", null).copy(url = "https://example.org/test")
        ObservedHeights.record(detected, 1080)
        assertEquals(listOf(detected, low), sortStreamsByQuality(listOf(low, detected)))
    }

    @Test fun snapshotEvaluatesEachRankExactlyOnce() {
        val items = (0 until 1000).toList()
        val counts = IntArray(items.size)
        val sorted = stableQualityOrder(items) { item ->
            counts[item]++
            item % 4
        }
        assertEquals(items.sortedByDescending { it % 4 }, sorted)
        assertEquals(true, counts.all { it == 1 })
    }

    @Test fun dashQualityUsesExplicitDimensions() {
        assertEquals(MediaQuality(1080, true), MediaQualityParser.dash(
            """<MPD><Representation width="1280" height="720"/><Representation width="1920" height="1080"/></MPD>""".toByteArray()
        ))
        assertEquals(null, MediaQualityParser.dash("""<MPD><Representation bandwidth="1080"/></MPD>""".toByteArray()))
    }

    @Test fun mixedProvidersReorderOnDetectionWithoutAnotherProvider() {
        val pending = stream("A", null).copy(url = "https://example.org/rank-update")
        val items = listOf(stream("B", "480p"), pending, stream("C", "720p"),
            stream("D", "1080p"), stream("E", "720p"), stream("F", "480p"), stream("G", null))
        val before = ObservedHeights.changes.value
        ObservedHeights.record(pending, 1080)
        assertEquals(before + 1, ObservedHeights.changes.value)
        ObservedHeights.record(pending, 1080)
        assertEquals(before + 1, ObservedHeights.changes.value)
        assertEquals(listOf("A","D","C","E","B","F","G"), sortStreamsByQuality(items).map { it.name })
    }
}
