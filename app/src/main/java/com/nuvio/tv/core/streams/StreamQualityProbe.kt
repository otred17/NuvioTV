package com.nuvio.tv.core.streams

import android.os.SystemClock
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Optional, display-only quality detection: two bounded byte-range GETs,
 * with at most two safe redirects per request. Headers may identify quality
 * without reading any media bytes.
 * No player, debrid resolver, torrent, or full media downloads are started.
 */
internal object StreamQualityProbe {
    val revision = MutableStateFlow(0L)
    private const val LIMIT = 256 * 1024
    private const val TAIL_LIMIT = 512 * 1024
    private const val REDIRECT_LIMIT = 2
    private val slots = Semaphore(2)
    private val locks = Array(32) { Mutex() }
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                Dns.SYSTEM.lookup(hostname).also { addresses ->
                    if (addresses.any { !isPublicAddress(it) }) throw UnknownHostException("Non-public probe address")
                }
        })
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
    private data class Sample(
        val bytes: ByteArray,
        val size: Long?,
        val partial: Boolean,
        val declaredQuality: MediaQuality? = null
    )

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val raw = address.address
        val first = raw[0].toInt() and 255
        val second = raw[1].toInt() and 255
        return if (raw.size == 4) first !in listOf(0, 127) &&
            !(first == 100 && second in 64..127) && !(first == 169 && second == 254)
        else (first and 0xFE) != 0xFC
    }

    private fun safeUrl(url: HttpUrl): Boolean {
        val host = url.host.trimEnd('.')
        if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
            host == "localhost" || host.endsWith(".local")) return false
        // Numeric hosts can bypass a transport's DNS callback.
        if (host.contains(':') || host.all { it.isDigit() || it == '.' }) {
            return runCatching { isPublicAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        }
        return true
    }


    fun eligible(stream: Stream): Boolean {
        val url = stream.url?.toHttpUrlOrNull() ?: return false
        return safeUrl(url) &&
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

    fun identity(stream: Stream): String? = if (eligible(stream)) key(stream) else null
    fun cached(stream: Stream): MediaQuality? = identity(stream)?.let { entry(it)?.quality }

    suspend fun detect(stream: Stream): MediaQuality? {
        if (!eligible(stream)) return null
        val key = key(stream)
        entry(key)?.let { return it.quality }
        val lock = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]
        return lock.withLock {
            entry(key)?.let { return@withLock it.quality }
            val quality = slots.withPermit {
                try {
                    withTimeoutOrNull(10_000L) {
                        val head = sample(stream, "bytes=0-${LIMIT - 1}", LIMIT) ?: return@withTimeoutOrNull null
                        head.declaredQuality ?: head.bytes.takeIf { it.size < LIMIT || head.size == it.size.toLong() }?.let { MediaQualityParser.hls(it) ?: MediaQualityParser.dash(it) }
                            ?: MediaQualityParser.matroska(head.bytes)
                            ?: MediaQualityParser.mp4(head.bytes)
                            ?: if (MediaQualityParser.isMp4(head.bytes) && head.partial &&
                                (head.size ?: 0) > LIMIT) {
                                sample(stream, "bytes=-$TAIL_LIMIT", TAIL_LIMIT)?.takeIf { it.partial }
                                    ?.let { it.declaredQuality ?: MediaQualityParser.mp4(it.bytes, allowTail = true) }
                            } else null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            synchronized(cache) {
                cache[key] = CacheEntry(quality, SystemClock.elapsedRealtime() + if (quality == null) 60_000L else 900_000L)
            }
            if (quality != null) revision.update { it + 1 }
            quality
        }
    }

    private suspend fun sample(stream: Stream, range: String, byteLimit: Int): Sample? {
        val origin = stream.url?.toHttpUrlOrNull() ?: return null
        var target = origin
        repeat(REDIRECT_LIMIT + 1) { hop ->
            val response = requestSample(stream, origin, target, range, byteLimit)
            response.sample?.let { return it }
            val next = response.redirect ?: return null
            if (hop == REDIRECT_LIMIT || !safeUrl(next) ||
                (target.scheme == "https" && next.scheme != "https")) return null
            target = next
        }
        return null
    }

    private data class SampleResponse(val sample: Sample? = null, val redirect: HttpUrl? = null)

    private suspend fun requestSample(
        stream: Stream, origin: HttpUrl, target: HttpUrl, range: String, byteLimit: Int
    ): SampleResponse = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(target)
        val sameOrigin = origin.scheme == target.scheme && origin.host == target.host && origin.port == target.port
        stream.behaviorHints?.proxyHeaders?.request.orEmpty().forEach { (name, value) ->
            val normalized = name.lowercase()
            // Never forward cookies, Authorization, Referer, or custom secrets to
            // a different origin. A redirected CDN can still serve public media.
            if ((sameOrigin || normalized in setOf("user-agent", "accept")) &&
                normalized !in setOf("range", "host", "content-length", "accept-encoding", "connection", "transfer-encoding")) {
                builder.header(name, value)
            }
        }
        val request = builder.header("Range", range).header("Accept-Encoding", "identity").get().build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resume(SampleResponse())
            }
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.code in setOf(301, 302, 303, 307, 308)) {
                            return@use SampleResponse(redirect = it.header("Location")?.let(target::resolve))
                        }
                        if (it.code != 200 && it.code != 206) return@use SampleResponse()
                        val contentRange = it.header("Content-Range")
                        if (range.startsWith("bytes=-") && (it.code != 206 ||
                                contentRange?.let { value ->
                                    val end = value.substringBefore('/').substringAfterLast('-').toLongOrNull()
                                    val total = value.substringAfter('/').toLongOrNull()
                                    end != null && total != null && end == total - 1
                                } != true)) return@use SampleResponse()
                        if (it.code == 206 && !range.startsWith("bytes=-") &&
                            contentRange?.startsWith("bytes 0-") != true) return@use SampleResponse()
                        val total = contentRange?.substringAfterLast('/')?.toLongOrNull()
                        val declared = MediaQualityParser.contentDispositionHeight(it.header("Content-Disposition"))
                            ?: MediaQualityParser.reportedHeight(target.pathSegments.lastOrNull())
                        if (declared != null) return@use SampleResponse(Sample(
                            byteArrayOf(), total, it.code == 206, MediaQuality(declared)
                        ))
                        val body = it.body ?: return@use SampleResponse()
                        val source = body.source()
                        val buffer = okio.Buffer()
                        while (buffer.size < byteLimit) {
                            val n = source.read(buffer, byteLimit.toLong() - buffer.size)
                            if (n <= 0L) break
                        }
                        SampleResponse(Sample(buffer.readByteArray(), total, it.code == 206))
                    }
                } catch (_: Exception) { SampleResponse() }
                if (continuation.isActive) continuation.resume(result)
            }
        })
    }
}
