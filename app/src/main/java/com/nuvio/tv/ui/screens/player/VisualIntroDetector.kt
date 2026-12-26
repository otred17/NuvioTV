package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.data.repository.SkipInterval
import com.nuvio.tv.data.repository.segmentCategory
import kotlin.math.abs

internal const val VISUAL_INTRO_PROVIDER = "local-visual-reference"
internal data class IntroFrame(val ms: Long, val hash: Long)
internal data class IntroReference(val episode: String, val endMs: Long, val frames: List<IntroFrame>)

/** A repeated visual sequence, never inferred from duration alone or a single frame. */
internal fun matchIntroReference(samples: List<IntroFrame>, reference: IntroReference): Long? {
    val sequence = samples.takeLast(4)
    if (sequence.size != 4 || sequence.map { it.hash }.distinct().size < 3) return null
    if (sequence.zipWithNext().any { (a,b) -> b.ms - a.ms !in 1500L..3500L }) return null
    val offsets = reference.frames.filter { java.lang.Long.bitCount(it.hash xor sequence.first().hash) <= 5 }
        .map { first -> sequence.first().ms - first.ms }
        .filter { offset -> sequence.all { sample ->
            reference.frames.any { abs(it.ms + offset - sample.ms) <= 850L &&
                java.lang.Long.bitCount(it.hash xor sample.hash) <= 5 }
        } }.distinct()
    if (offsets.isEmpty() || offsets.maxOrNull()!! - offsets.minOrNull()!! > 1500L) return null
    // Leave a short margin at the end rather than risking cutting into dialogue.
    val end = reference.endMs + offsets.minOrNull()!! - 3000L
    return end.takeIf { it - sequence.last().ms in 5000L..180000L && it <= 240000L }
}

/** Session-only bounded memory, no screenshots persisted, no additional network or decoder. */
internal class VisualIntroDetector(context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val activity = context.getSystemService(android.app.ActivityManager::class.java)
    private val lowMemory = activity?.isLowRamDevice != false || android.app.ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it) }.totalMem in 1L..(2L * 1024 * 1024 * 1024)
    private val sampleStep = 2000L
    private val references = LinkedHashMap<String, IntroReference>()
    private val samples = ArrayDeque<IntroFrame>()
    private val learned = ArrayList<IntroFrame>()
    private var family: String? = null
    private var episode: String? = null
    private var stream: String? = null
    private var last = -1L
    private var pending = false
    private var generation = 0L
    private var interval: SkipInterval? = null
    private var referenceEnd = -1L

    fun intervalFor(video: String?, url: String): SkipInterval? =
        interval.takeIf { episode == video && stream == url }

    fun sample(familyId: String, video: String, url: String, position: Long,
               known: SkipInterval?, surface: SurfaceView, current: () -> Boolean) {
        if (lowMemory || Build.VERSION.SDK_INT < 26 || Looper.myLooper() != Looper.getMainLooper()) return
        if (family != familyId || episode != video || stream != url) {
            family = familyId; episode = video; stream = url
            samples.clear(); learned.clear(); interval = null; last = -1L; referenceEnd = -1L; generation++
        }
        if (position !in 0L..240000L || pending || !surface.holder.surface.isValid) return
        if (last >= 0 && (position < last || position - last > 5500L)) {
            samples.clear(); learned.clear(); last = -1L
        }
        if (last >= 0 && position - last < sampleStep) return
        val prior = references[familyId]?.takeIf { it.episode != video }
        if (known == null && (prior == null || interval != null)) return
        val end = known?.let { (it.endTime * 1000).toLong() }
        if (known != null && (position < known.startTime * 1000 || position >= end!! || end > 240000L)) return
        if (end != null && referenceEnd != end) { learned.clear(); referenceEnd = end }
        last = position
        pending = true
        val stamp = generation
        val bitmap = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface, bitmap, { result ->
                try {
                    if (result != PixelCopy.SUCCESS || stamp != generation || !current()) return@request
                    val hash = fingerprint(bitmap) ?: return@request
                    val frame = IntroFrame(position, hash)
                    if (end != null) {
                        if (learned.size < 120) learned.add(frame)
                        if (learned.size >= 8 && learned.map { it.hash }.distinct().size >= 6) {
                            references[familyId] = IntroReference(video, end, learned.toList())
                            while (references.size > 4) references.remove(references.keys.first())
                        }
                    } else if (prior != null) {
                        samples.addLast(frame)
                        while (samples.size > 4) samples.removeFirst()
                        val target = matchIntroReference(samples.toList(), prior)
                        if (target != null) interval = SkipInterval(samples.first().ms / 1000.0,
                            target / 1000.0, "intro", VISUAL_INTRO_PROVIDER)
                    }
                } finally { pending = false; bitmap.recycle() }
            }, handler)
        } catch (_: RuntimeException) { pending = false; bitmap.recycle() }
    }

    private fun fingerprint(bitmap: Bitmap): Long? {
        val pixels = IntArray(72)
        bitmap.getPixels(pixels, 0, 9, 0, 0, 9, 8)
        val gray = pixels.map { (android.graphics.Color.red(it) * 3 +
            android.graphics.Color.green(it) * 6 + android.graphics.Color.blue(it)) / 10 }
        if (gray.maxOrNull()!! - gray.minOrNull()!! < 45) return null
        var hash = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            if (gray[y*9+x] > gray[y*9+x+1]) hash = hash or (1L shl (y*8+x))
        }
        return hash.takeIf { java.lang.Long.bitCount(it) in 10..54 }
    }
}

internal fun PlayerRuntimeController.sampleVisualIntro(player: ExoPlayer, position: Long) {
    if (!skipIntroEnabled || !playerSettingsInitialized || !player.isPlaying ||
        !hasRenderedFirstFrame || _uiState.value.isBuffering || isInBackground ||
        _playbackTimeline.value.isLive || contentType.equals("movie", true)) return
    val show = contentId ?: return
    val video = currentVideoId ?: return
    if (currentEpisode == null || video == show) return
    val family = "$show:${currentSeason ?: 0}"
    val url = currentStreamUrl
    val surface = exoPlayerView?.videoSurfaceView as? SurfaceView ?: return
    val known = skipIntervals.firstOrNull { segmentCategory(it.type) == "opening" &&
        it.provider != VISUAL_INTRO_PROVIDER }
    visualIntroDetector.sample(family, video, url, position, known, surface) {
        skipIntroEnabled && currentVideoId == video && currentStreamUrl == url &&
            player.isPlaying && !isInBackground && abs(player.currentPosition - position) < 1800L
    }
}
