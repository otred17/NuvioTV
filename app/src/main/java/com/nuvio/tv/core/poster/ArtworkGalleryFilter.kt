package com.nuvio.tv.core.poster

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max

internal const val ARTWORK_GRID = 12
private const val SAMPLE_SCALE = 3
private const val MAX_THUMB_BYTES = 192 * 1024
private const val MAX_FINGERPRINTS_PER_PASS = 120
private const val GALLERY_TIMEOUT_MS = 8_000L

/** An area-averaged spatial colour signature; independent of file bytes or language metadata. */
internal class ArtworkVisualFingerprint(val cells: IntArray) {
    init { require(cells.size == ARTWORK_GRID * ARTWORK_GRID) }
}

private fun channel(pixel: Int, shift: Int) = (pixel shr shift) and 255
private fun perceptualDistance(a: Int, b: Int): Int =
    (abs(channel(a, 16) - channel(b, 16)) + abs(channel(a, 8) - channel(b, 8)) +
        abs(channel(a, 0) - channel(b, 0))) / 3

private fun luma(pixel: Int): Int =
    (channel(pixel, 16) * 77 + channel(pixel, 8) * 150 + channel(pixel, 0) * 29) shr 8

/**
 * Localized typography may alter a patch of the same artwork. Compare most of
 * the full image's spatial colour and edge structure, rather than filenames or
 * a global histogram (which cannot distinguish different art with similar
 * palettes). Thresholds are deliberately conservative: retain uncertain art.
 */
internal fun sameArtwork(a: ArtworkVisualFingerprint, b: ArtworkVisualFingerprint): Boolean {
    if (a.cells.contentEquals(b.cells)) return true
    val n = a.cells.size
    val distances = IntArray(n) { perceptualDistance(a.cells[it], b.cells[it]) }
    if (distances.count { it <= 20 } < n * 78 / 100) return false
    distances.sort()
    val retained = n * 3 / 4
    if (distances.take(retained).average() > 10.0) return false

    var meaningfulEdges = 0
    var agreeingEdges = 0
    fun compareEdge(i: Int, j: Int) {
        // Typography can create many edges inside one changed region. Ignore
        // edges there, but require the common part to contain enough texture.
        if (perceptualDistance(a.cells[i], b.cells[i]) > 20 || perceptualDistance(a.cells[j], b.cells[j]) > 20) return
        val left = luma(a.cells[i]) - luma(a.cells[j])
        val right = luma(b.cells[i]) - luma(b.cells[j])
        if (max(abs(left), abs(right)) >= 26) {
            meaningfulEdges++
            if (abs(left - right) <= 25) agreeingEdges++
        }
    }
    for (y in 0 until ARTWORK_GRID) for (x in 0 until ARTWORK_GRID) {
        val i = y * ARTWORK_GRID + x
        if (x + 1 < ARTWORK_GRID) compareEdge(i, i + 1)
        if (y + 1 < ARTWORK_GRID) compareEdge(i, i + ARTWORK_GRID)
    }
    // If the only differences are the details in mostly flat images, don't
    // infer duplication from the common background alone.
    return meaningfulEdges >= 16 && agreeingEdges * 100 >= meaningfulEdges * 70
}

/** [choices] is already sorted by preferred language. Keep a stored selection even
 * when another language's otherwise identical artwork would normally replace it. */
internal fun uniqueArtworkChoices(
    choices: List<TitleArtworkChoice>,
    fingerprints: Map<String, ArtworkVisualFingerprint>,
    protectedPaths: Set<String>
): List<TitleArtworkChoice> {
    val accepted = linkedSetOf<String>()
    val acceptedFingerprints = mutableListOf<ArtworkVisualFingerprint>()
    val ordered = choices.distinctBy { it.path }
    for (choice in ordered.filter { it.path in protectedPaths }) {
        accepted += choice.path
        fingerprints[choice.path]?.let(acceptedFingerprints::add)
    }
    for (choice in ordered) {
        if (choice.path in accepted) continue
        val fingerprint = fingerprints[choice.path]
        // Do not hide a potentially unique image just because its download,
        // decode or the scan's time budget was exhausted.
        if (fingerprint == null || acceptedFingerprints.none { sameArtwork(it, fingerprint) }) {
            accepted += choice.path
            fingerprint?.let(acceptedFingerprints::add)
        }
    }
    return ordered.filter { it.path in accepted }
}

/**
 * Fingerprint only the gallery currently opened by the user, not home cards or
 * every catalog. Small CDN thumbnails, cancellable requests, global concurrency
 * and byte/time limits protect low-memory TVs. Store signatures, never bitmaps.
 */
internal object ArtworkGalleryFilter {
    private val networkSlots = Semaphore(3)
    private val signatureCache = object : LinkedHashMap<String, ArtworkVisualFingerprint>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArtworkVisualFingerprint>?): Boolean =
            size > 512
    }
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    suspend fun filter(
        choices: List<TitleArtworkChoice>,
        isPoster: Boolean,
        protectedPaths: Set<String>
    ): List<TitleArtworkChoice> = withContext(Dispatchers.Default) {
        val ordered = choices.distinctBy { it.path }
        if (ordered.size <= 1) return@withContext ordered
        val size = if (isPoster) "w92" else "w300"
        val signatures = ConcurrentHashMap<String, ArtworkVisualFingerprint>()
        val missing = ordered.filter { choice ->
            val key = size + choice.path
            synchronized(signatureCache) { signatureCache[key] }?.let { signatures[choice.path] = it }
            choice.path !in signatures.keys
        }
        val prioritized = (missing.filter { it.path in protectedPaths } + missing).distinctBy { it.path }
            .take(MAX_FINGERPRINTS_PER_PASS)
        val index = AtomicInteger()
        withTimeoutOrNull(GALLERY_TIMEOUT_MS) {
            coroutineScope {
                repeat(minOf(3, prioritized.size)) {
                    launch(Dispatchers.IO) {
                        while (true) {
                            val choice = prioritized.getOrNull(index.getAndIncrement()) ?: break
                            val key = size + choice.path
                            val fingerprint = synchronized(signatureCache) { signatureCache[key] } ?:
                                networkSlots.withPermit {
                                    val url = artworkUrl(choice.path, size) ?: return@withPermit null
                                    val bytes = download(url) ?: return@withPermit null
                                    decodeSignature(bytes)
                                }
                            if (fingerprint != null) {
                                signatures[choice.path] = fingerprint
                                synchronized(signatureCache) { signatureCache[key] = fingerprint }
                            }
                        }
                    }
                }
            }
        }
        uniqueArtworkChoices(ordered, signatures, protectedPaths)
    }

    /** Only called with validated TMDB CDN artwork URLs. */
    private suspend fun download(url: String): ByteArray? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resume(null)
            }
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (!it.isSuccessful) return@use null
                        val body = it.body ?: return@use null
                        if (body.contentLength() > MAX_THUMB_BYTES) return@use null
                        body.byteStream().use { stream ->
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                if (output.size() + read > MAX_THUMB_BYTES) return@use null
                                output.write(buffer, 0, read)
                            }
                            output.toByteArray()
                        }
                    }
                } catch (_: IOException) { null }
                if (continuation.isActive) continuation.resume(result)
            }
        })
    }

    private fun decodeSignature(bytes: ByteArray): ArtworkVisualFingerprint? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..600 || bounds.outHeight !in 1..900) return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val sample = ARTWORK_GRID * SAMPLE_SCALE
        var scaled: Bitmap? = null
        return try {
            val image = Bitmap.createScaledBitmap(decoded, sample, sample, true)
            scaled = image
            val pixels = IntArray(sample * sample)
            image.getPixels(pixels, 0, sample, 0, 0, sample, sample)
            ArtworkVisualFingerprint(IntArray(ARTWORK_GRID * ARTWORK_GRID) { cell ->
                val x = (cell % ARTWORK_GRID) * SAMPLE_SCALE
                val y = (cell / ARTWORK_GRID) * SAMPLE_SCALE
                var red = 0
                var green = 0
                var blue = 0
                for (dy in 0 until SAMPLE_SCALE) for (dx in 0 until SAMPLE_SCALE) {
                    val pixel = pixels[(y + dy) * sample + x + dx]
                    red += channel(pixel, 16)
                    green += channel(pixel, 8)
                    blue += channel(pixel, 0)
                }
                val count = SAMPLE_SCALE * SAMPLE_SCALE
                (red / count shl 16) or (green / count shl 8) or (blue / count)
            })
        } catch (_: RuntimeException) { null }
        finally {
            if (scaled != null && scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    }
}
