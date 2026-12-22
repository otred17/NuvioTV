package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Stream

internal fun reportedStreamHeight(stream: Stream): Int? =
    stream.quality?.trim()?.toIntOrNull()?.takeIf { it in 100..8640 }
        ?: MediaQualityParser.reportedHeight(
            stream.quality, stream.name, stream.title, stream.behaviorHints?.filename,
            stream.url?.substringBefore('?')?.substringAfterLast('/')
        )

/** Snapshot keys before sorting; a comparator must never read changing probe state. */
internal fun <T> stableQualityOrder(items: List<T>, rank: (T) -> Int): List<T> =
    items.map { item -> item to rank(item) }
        .sortedByDescending { it.second }
        .map { it.first }

/** Display order only. Network detection updates the visible label, not focus or list order. */
internal fun sortStreamsByQuality(streams: List<Stream>): List<Stream> =
    stableQualityOrder(streams) { reportedStreamHeight(it) ?: 0 }
