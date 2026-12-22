package com.nuvio.tv.core.tmdb

import android.os.SystemClock
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbImage
import java.util.LinkedHashMap
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Select only artwork actually tagged Arabic by TMDB; never fabricate or edit a poster. */
internal fun selectArabicPosterPath(images: List<TmdbImage>): String? =
    images.asSequence()
        .filter { it.iso6391.equals("ar", ignoreCase = true) }
        .mapNotNull { it.filePath?.takeIf { path -> path.startsWith("/") && path.length > 1 } }
        .firstOrNull()

internal fun arabicPosterMediaType(type: String): String? =
    when (type.lowercase(Locale.ROOT)) {
        "movie", "film" -> "movie"
        "series", "tv", "show", "tvshow", "anime" -> "tv"
        else -> null
    }

internal fun arabicPosterLookupId(contentId: String, imdbId: String?): String? {
    val clean = contentId.trim().removePrefix("movie:").removePrefix("series:")
    val imdb = Regex("^tt[0-9]+$")
    val original = clean.substringBefore(':')
    if (imdb.matches(original)) return original
    if (clean.startsWith("tmdb:")) {
        val numeric = clean.removePrefix("tmdb:").substringBefore(':')
        if ((numeric.toIntOrNull() ?: 0) > 0) return "tmdb:$numeric"
    }
    return imdbId?.trim()?.substringBefore(':')?.takeIf { imdb.matches(it) }
}

/**
 * Lightweight per-visible-card artwork lookup. No full metadata fetch, no
 * changes to content IDs or source data, bounded concurrency and negative cache.
 */
@Singleton
class ArabicPosterResolver @Inject constructor(
    private val tmdbApi: TmdbApi,
    private val tmdbService: TmdbService
) {
    private data class Artwork(val poster: String?, val logo: String?)
    private data class Result(val artwork: Artwork?, val until: Long) {
        fun url(logo: Boolean) = if (logo) artwork?.logo else artwork?.poster
    }
    private val cache = object : LinkedHashMap<String, Result>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>?): Boolean = size > 1024
    }
    private val network = Semaphore(3)
    private val locks = Array(64) { Mutex() }

    private fun key(id: String, type: String, imdbId: String?): String? =
        arabicPosterLookupId(id, imdbId)?.let { "$type:$it" }
    private fun entry(key: String): Result? = synchronized(cache) {
        cache[key]?.takeIf { it.until > SystemClock.elapsedRealtime() }
    }

    fun cached(id: String, type: String, imdbId: String?, logo: Boolean = false): String? =
        arabicPosterMediaType(type)?.let { mediaType -> key(id, mediaType, imdbId)?.let { entry(it)?.url(logo) } }

    suspend fun resolve(id: String, type: String, imdbId: String?, logo: Boolean = false): String? {
        val mediaType = arabicPosterMediaType(type) ?: return null
        val lookupId = arabicPosterLookupId(id, imdbId) ?: return null
        if (BuildConfig.TMDB_API_KEY.isBlank()) return null
        val requestKey = key(id, mediaType, imdbId) ?: return null
        entry(requestKey)?.let { return it.url(logo) }
        return withContext(Dispatchers.IO) {
            // Reuse the same request for rows showing the same item.
            val lock = locks[(requestKey.hashCode() and Int.MAX_VALUE) % locks.size]
            lock.withLock {
                entry(requestKey)?.let { return@withLock it.url(logo) }
                var ttl = 30_000L // transient network/error; retry on a later visit
                val artwork = try {
                    network.withPermit {
                        val tmdbId = tmdbService.ensureTmdbId(lookupId, mediaType)?.toIntOrNull()
                        if (tmdbId == null || tmdbId <= 0) {
                            null
                        } else {
                            val response = if (mediaType == "tv") {
                                tmdbApi.getTvImages(tmdbId, BuildConfig.TMDB_API_KEY, "ar")
                            } else {
                                tmdbApi.getMovieImages(tmdbId, BuildConfig.TMDB_API_KEY, "ar")
                            }
                            if (!response.isSuccessful || response.body() == null) null
                            else {
                                ttl = 6 * 60 * 60 * 1000L
                                Artwork(
                                    poster = selectArabicPosterPath(response.body()?.posters.orEmpty())
                                        ?.let { "https://image.tmdb.org/t/p/w500$it" },
                                    logo = selectArabicPosterPath(response.body()?.logos.orEmpty())
                                        ?.let { "https://image.tmdb.org/t/p/w500$it" }
                                )
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                synchronized(cache) { cache[requestKey] = Result(artwork, SystemClock.elapsedRealtime() + ttl) }
                if (logo) artwork?.logo else artwork?.poster
            }
        }
    }
}
