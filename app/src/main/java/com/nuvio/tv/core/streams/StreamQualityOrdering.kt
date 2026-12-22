package com.nuvio.tv.core.streams

import com.nuvio.tv.domain.model.Stream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun reportedStreamHeight(stream: Stream): Int? =
    stream.quality?.trim()?.toIntOrNull()?.takeIf { it in 100..8640 }
        ?: MediaQualityParser.reportedHeight(
            stream.quality, stream.name, stream.title, stream.behaviorHints?.filename,
            stream.url?.toHttpUrlOrNull()?.pathSegments?.lastOrNull()
        )

/** Display order only. Unknown stays last; equal resolutions retain source order. */
internal fun sortStreamsByQuality(streams: List<Stream>): List<Stream> =
    streams.sortedByDescending { reportedStreamHeight(it) ?: StreamQualityProbe.cached(it)?.height ?: 0 }
