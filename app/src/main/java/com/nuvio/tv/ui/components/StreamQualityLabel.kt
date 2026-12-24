package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.core.streams.MediaQuality
import com.nuvio.tv.core.streams.reportedStreamHeight
import com.nuvio.tv.core.streams.StreamQualityProbe
import com.nuvio.tv.core.streams.qualityDisplayName
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

/** Publish detected heights independently of playback and list identity. */
@Composable
internal fun rememberStreamDisplayNameWithQuality(stream: Stream, fallback: String, allowProbe: Boolean = false): String {
    val base = remember(stream, fallback) { stream.getDisplayNameOrNull() ?: fallback }
    val unknown = stringResource(R.string.stream_quality_unknown)
    val reported = remember(stream) {
        reportedStreamHeight(stream)
    }
    // Final plugin callbacks may update subtitle metadata; keep the quality job
    // alive when the URL and request headers are unchanged.
    val measured by produceState<MediaQuality?>(null, stream.url, stream.behaviorHints?.proxyHeaders?.request, reported, allowProbe) {
        value = if (reported == null) withContext(Dispatchers.IO) { StreamQualityProbe.cached(stream) } else null
        value?.let { com.nuvio.tv.core.streams.ObservedHeights.record(stream, it.height) }
        if (reported == null && allowProbe && value == null) {
            delay(200) // ignore transient cards during rapid scrolling
            value = try {
                withTimeoutOrNull(12_000L) {
                    withContext(Dispatchers.IO) { StreamQualityProbe.detect(stream) }?.also {
                        com.nuvio.tv.core.streams.ObservedHeights.record(stream, it.height)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    val label = reported?.let { "${it}p" } ?: measured?.let {
        val height = "${it.height}p"
        if (it.adaptive) stringResource(R.string.stream_quality_up_to, height) else height
    }
    return if (label == null) base else qualityDisplayName(base, label, unknown)
}
