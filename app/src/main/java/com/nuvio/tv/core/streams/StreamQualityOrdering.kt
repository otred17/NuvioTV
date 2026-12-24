package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Stream

private val standardHeights = setOf(240, 360, 480, 540, 576, 720, 800, 900, 1080, 1440, 2160, 4320)

// Bounded, in-memory only. Notify active lists without retaining listeners or stream URLs in the signal.
internal object ObservedHeights {
    private val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val changes: kotlinx.coroutines.flow.StateFlow<Long> = revision
    private data class Key(val url: String, val headers: Map<String, String>?)
    private val values = linkedMapOf<Key, Pair<Int, Long>>()
    private fun key(stream: Stream) = stream.url?.let { Key(it, stream.behaviorHints?.proxyHeaders?.request) }

    @Synchronized fun record(stream: Stream, height: Int) {
        val k = key(stream) ?: return
        if (height !in 100..8640) return
        val changed = this.height(stream) != height
        values[k] = height to System.nanoTime()
        if (changed) revision.value += 1L
        if (values.size > 256) values.remove(values.keys.first())
    }

    @Synchronized fun height(stream: Stream): Int? {
        val k = key(stream) ?: return null
        val result = values[k] ?: return null
        return result.first.takeIf { System.nanoTime() - result.second < 900_000_000_000L }
    }
}

internal fun reportedStreamHeight(stream: Stream): Int? =
    stream.quality?.trim()?.toIntOrNull()?.takeIf { it in 100..8640 }
        ?: stream.qualityValue.takeIf { it in standardHeights }
        ?: MediaQualityParser.reportedHeight(
            stream.quality, stream.behaviorHints?.filename, stream.title, stream.name, stream.description,
            stream.url?.substringBefore('?')?.substringAfterLast('/')
        )

/** Snapshot keys before sorting; a comparator must never read changing probe state. */
internal fun <T> stableQualityOrder(items: List<T>, rank: (T) -> Int): List<T> =
    items.map { item -> item to rank(item) }
        .sortedByDescending { it.second }
        .map { it.first }

/** Display order only. Keep the existing torrent seed tie-break. */
private val seedLabel = Regex("(?:👤|🌱|\\bseeders?\\s*[:=]?|\\bseeds\\s*[:=]?)\\s*([0-9]{1,7})(?![0-9])", RegexOption.IGNORE_CASE)

internal fun reportedSeedCount(stream: Stream): Int? {
    if (!stream.isTorrent()) return null
    return sequenceOf(stream.description, stream.title, stream.name)
        .filterNotNull().mapNotNull { seedLabel.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        .firstOrNull()
}

internal fun sortStreamsByQuality(streams: List<Stream>): List<Stream> {
    data class Ranked(val stream: Stream, val height: Int, val seeds: Int)
    return streams.map {
        Ranked(it, ObservedHeights.height(it) ?: reportedStreamHeight(it) ?: 0, reportedSeedCount(it) ?: -1)
    }.sortedWith(compareByDescending<Ranked> { it.height }.thenByDescending { it.seeds })
        .map { it.stream }
}
