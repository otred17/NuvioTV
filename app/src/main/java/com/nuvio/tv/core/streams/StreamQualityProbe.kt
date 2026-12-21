package com.nuvio.tv.core.streams

import android.os.SystemClock
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Optional, display-only quality detection: at most two bounded byte-range GETs.
 * No player, debrid resolver, torrent, or full media downloads are started.
 */
internal object StreamQualityProbe {
    private const val LIMIT = 128 * 1024
    private val slots = Semaphore(2)
    private val locks = Array(32) { Mutex() }
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private data class CacheEntry(val quality: MediaQuality?, val expires: Long)
    private val cache = object : LinkedHashMap<String, CacheEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean = size > 256
    }
    private data class Sample(val bytes: ByteArray, val size: Long?, val partial: Boolean)

    fun eligible(stream: Stream): Boolean {
        val url = stream.url?.toHttpUrlOrNull() ?: return false
        if (url.host == "localhost" || url.host.endsWith(".local") || url.host == "127.0.0.1" || url.host == "::1") return false
        return url.username.isEmpty() && url.password.isEmpty() &&
            !stream.isTorrent() && !stream.isUsenet() && !stream.isYouTube() &&
            !stream.isDirectDebrid() && !stream.debridResolved && stream.serverTarget == null &&
            stream.infoHash.isNullOrBlank() && stream.clientResolve == null &&
            stream.behaviorHints?.clearKeys.isNullOrBlank()
    }

    private fun key(stream: Stream): String {
        val raw = stream.url.orEmpty() + "\u0000" +
            stream.behaviorHints?.proxyHeaders?.request.orEmpty().toSortedMap().entries.joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun entry(key: String) = synchronized(cache) {
        cache[key]?.takeIf { it.expires > SystemClock.elapsedRealtime() }
    }

    fun cached(stream: Stream): MediaQuality? = if (eligible(stream)) entry(key(stream))?.quality else null

    suspend fun detect(stream: Stream): MediaQuality? {
        if (!eligible(stream)) return null
        val key = key(stream)
        entry(key)?.let { return it.quality }
        val lock = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]
        return lock.withLock {
            entry(key)?.let { return@withLock it.quality }
            val quality = slots.withPermit {
                try {
                    val head = sample(stream, "bytes=0-${LIMIT - 1}") ?: return@withPermit null
                    head.bytes.takeIf { it.size < LIMIT || head.size == it.size.toLong() }?.let(MediaQualityParser::hls)
                        ?: MediaQualityParser.matroska(head.bytes)
                        ?: MediaQualityParser.mp4(head.bytes)
                        ?: if (MediaQualityParser.isMp4(head.bytes) && head.partial &&
                            (head.size ?: 0) > LIMIT) {
                            sample(stream, "bytes=-$LIMIT")?.takeIf { it.partial }
                                ?.let { MediaQualityParser.mp4(it.bytes, allowTail = true) }
                        } else null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            synchronized(cache) {
                cache[key] = CacheEntry(quality, SystemClock.elapsedRealtime() + if (quality == null) 60_000L else 900_000L)
            }
            quality
        }
    }

    private suspend fun sample(stream: Stream, range: String): Sample? = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(requireNotNull(stream.url))
        // Send the same per-source headers to its exact original host only.
        // Never follow redirects with cookies, tokens or referer headers.
        stream.behaviorHints?.proxyHeaders?.request.orEmpty().forEach { (name, value) ->
            if (name.lowercase() !in setOf("range", "host", "content-length", "accept-encoding", "connection", "transfer-encoding")) {
                builder.header(name, value)
            }
        }
        val request = builder.header("Range", range).header("Accept-Encoding", "identity").get().build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resume(null)
            }
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.code != 200 && it.code != 206) return@use null
                        val contentRange = it.header("Content-Range")
                        if (range.startsWith("bytes=-") && (it.code != 206 ||
                                contentRange?.let { value ->
                                    val end = value.substringBefore('/').substringAfterLast('-').toLongOrNull()
                                    val total = value.substringAfter('/').toLongOrNull()
                                    end != null && total != null && end == total - 1
                                } != true)) return@use null
                        if (it.code == 206 && !range.startsWith("bytes=-") &&
                            contentRange?.startsWith("bytes 0-") != true) return@use null
                        val body = it.body ?: return@use null
                        val source = body.source()
                        val buffer = okio.Buffer()
                        while (buffer.size < LIMIT) {
                            val n = source.read(buffer, LIMIT.toLong() - buffer.size)
                            if (n <= 0L) break
                        }
                        val total = it.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        Sample(buffer.readByteArray(), total, it.code == 206)
                    }
                } catch (_: Exception) { null }
                if (continuation.isActive) continuation.resume(result)
            }
        })
    }
}
