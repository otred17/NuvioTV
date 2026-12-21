package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.core.streams.MediaQualityParser
import com.nuvio.tv.core.streams.StreamQualityProbe
import com.nuvio.tv.core.streams.qualityDisplayName
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Only changes the existing label; never changes list identity, ranking or playback. */
@Composable
internal fun rememberStreamDisplayNameWithQuality(stream: Stream, fallback: String): String {
    val base = remember(stream, fallback) { stream.getDisplayNameOrNull() ?: fallback }
    val unknown = stringResource(R.string.stream_quality_unknown)
    val reported = remember(stream) {
        stream.quality?.trim()?.toIntOrNull()?.takeIf { it in 100..8640 }
            ?: MediaQualityParser.reportedHeight(
                stream.quality, stream.name, stream.title, stream.behaviorHints?.filename,
                stream.url?.substringBefore('?')?.substringAfterLast('/')
            )
    }
    val cached = remember(stream) { if (reported == null) StreamQualityProbe.cached(stream) else null }
    val measured by produceState(cached, stream, reported) {
        value = cached
        if (reported == null && value == null && StreamQualityProbe.eligible(stream)) {
            delay(250) // rapidly scrolled-off rows do not start network requests
            value = withContext(Dispatchers.IO) { StreamQualityProbe.detect(stream) }
        }
    }
    val label = reported?.let { "${it}p" } ?: measured?.let {
        val height = "${it.height}p"
        if (it.adaptive) stringResource(R.string.stream_quality_up_to, height) else height
    }
    return if (label == null) base else qualityDisplayName(base, label, unknown)
}
