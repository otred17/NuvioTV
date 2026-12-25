package com.nuvio.tv.core.tmdb

import android.os.SystemClock
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbImage
import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import java.text.Normalizer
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

internal fun arabicPosterLookupId(contentId: String, imdbId: String?, explicitTmdbId: Int? = null, mediaType: String? = null): String? {
    val clean = contentId.trim().removePrefix("movie:").removePrefix("series:")
    val imdb = Regex("^tt[0-9]+$", RegexOption.IGNORE_CASE)
    val imdbCandidate = clean.removePrefix("imdb:").substringBefore(':')
    if (imdb.matches(imdbCandidate)) return imdbCandidate.lowercase(Locale.ROOT)
    if (clean.startsWith("tmdb:")) {
        val rest = clean.removePrefix("tmdb:")
        val declaredType = arabicPosterMediaType(rest.substringBefore(':'))
        if (mediaType != null && declaredType != null && mediaType != declaredType) return null
        val numeric = rest.removePrefix("movie:").removePrefix("tv:")
            .removePrefix("series:").substringBefore(':')
        if ((numeric.toIntOrNull() ?: 0) > 0) return "tmdb:$numeric"
    }
    if (explicitTmdbId != null && explicitTmdbId > 0) return "tmdb:$explicitTmdbId"
    return imdbId?.trim()?.removePrefix("imdb:")?.substringBefore(':')
        ?.takeIf { imdb.matches(it) }?.lowercase(Locale.ROOT)
}

private val YEAR_PREFIX = Regex("^\\s*\\(?(18[0-9]{2}|19[0-9]{2}|20[0-9]{2}|21[0-9]{2})(?:$|[-–—/\\s)])")
internal fun arabicPosterYear(releaseInfo: String?, released: String?): Int? {
    val a = releaseInfo?.let { YEAR_PREFIX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    val b = released?.let { YEAR_PREFIX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    return if (a != null && b != null && a != b) null else a ?: b
}

private fun normalizedPosterTitle(title: String): String =
    Normalizer.normalize(title, Normalizer.Form.NFKC)
        .replace('’', '\'')
        .trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

/** Never guess from a similarly named work or a candidate on an incomplete result page. */
internal fun exactPosterIdentity(
    title: String,
    year: Int,
    mediaType: String,
    candidates: List<TmdbDiscoverResult>,
    totalPages: Int?
): Int? {
    if (totalPages != 1) return null
    val query = normalizedPosterTitle(title)
    if (query.length !in 2..160 || year !in 1800..2199) return null
    return candidates.asSequence().filter { candidate ->
        val names = if (mediaType == "movie") listOf(candidate.title, candidate.originalTitle)
            else listOf(candidate.name, candidate.originalName)
        val date = if (mediaType == "movie") candidate.releaseDate else candidate.firstAirDate
        candidate.id > 0 && date?.take(4)?.toIntOrNull() == year &&
            names.filterNotNull().any { normalizedPosterTitle(it) == query }
    }.map { it.id }.distinct().toList().singleOrNull()
}

private fun titleLookupKey(title: String?, year: Int?, allowed: Boolean): String? {
    if (!allowed || title.isNullOrBlank() || year == null) return null
    // Do not send URLs, private identifiers or filenames to the public search API.
    val query = normalizedPosterTitle(title)
    if (query.length !in 2..160 || year !in 1800..2199 ||
        query.contains("://") || query.contains('/') || query.contains('\\') || query.contains('@')) return null
    return "title:$year:$query"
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

    private fun key(
        id: String, type: String, imdbId: String?, explicitTmdbId: Int?,
        title: String?, year: Int?, allowTitleLookup: Boolean
    ): String? = (arabicPosterLookupId(id, imdbId, explicitTmdbId, type)
        ?: titleLookupKey(title, year, allowTitleLookup))?.let { "$type:$it" }
    private fun entry(key: String): Result? = synchronized(cache) {
        cache[key]?.takeIf { it.until > SystemClock.elapsedRealtime() }
    }

    fun cached(
        id: String, type: String, imdbId: String?, logo: Boolean = false,
        explicitTmdbId: Int? = null, title: String? = null, year: Int? = null, allowTitleLookup: Boolean = false
    ): String? = arabicPosterMediaType(type)?.let { mediaType ->
        key(id, mediaType, imdbId, explicitTmdbId, title, year, allowTitleLookup)?.let { entry(it)?.url(logo) }
    }

    suspend fun resolve(
        id: String, type: String, imdbId: String?, logo: Boolean = false,
        explicitTmdbId: Int? = null, title: String? = null, year: Int? = null, allowTitleLookup: Boolean = false
    ): String? {
        val mediaType = arabicPosterMediaType(type) ?: return null
        val lookupId = arabicPosterLookupId(id, imdbId, explicitTmdbId, mediaType)
        if (BuildConfig.TMDB_API_KEY.isBlank()) return null
        val requestKey = key(id, mediaType, imdbId, explicitTmdbId, title, year, allowTitleLookup) ?: return null
        entry(requestKey)?.let { return it.url(logo) }
        return withContext(Dispatchers.IO) {
            // Reuse the same request for rows showing the same item.
            val lock = locks[(requestKey.hashCode() and Int.MAX_VALUE) % locks.size]
            lock.withLock {
                entry(requestKey)?.let { return@withLock it.url(logo) }
                var ttl = 30_000L // transient network/error; retry on a later visit
                val artwork = try {
                    network.withPermit {
                        val tmdbId = if (lookupId != null) {
                            tmdbService.ensureTmdbId(lookupId, mediaType)?.toIntOrNull()
                        } else if (title != null && year != null) {
                            val language = if (title.any { it in '\u0600'..'\u06ff' }) "ar-SA" else "en-US"
                            val response = tmdbApi.searchArtworkIdentity(
                                mediaType, BuildConfig.TMDB_API_KEY, title.trim(), language,
                                year.takeIf { mediaType == "movie" }, year.takeIf { mediaType == "tv" }
                            )
                            val body = response.body()?.takeIf { response.isSuccessful }
                            exactPosterIdentity(title, year, mediaType, body?.results.orEmpty(), body?.totalPages)
                                .also { if (body != null && it == null) ttl = 60 * 60 * 1000L }
                        } else null
                        if (tmdbId == null || tmdbId <= 0) {
                            null
                        } else {
                            val canonicalKey = "$mediaType:tmdb:$tmdbId"
                            entry(canonicalKey)?.let { cached ->
                                ttl = (cached.until - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                                return@withPermit cached.artwork
                            }
                            val response = if (mediaType == "tv") {
                                tmdbApi.getTvImages(tmdbId, BuildConfig.TMDB_API_KEY, "ar")
                            } else {
                                tmdbApi.getMovieImages(tmdbId, BuildConfig.TMDB_API_KEY, "ar")
                            }
                            if (!response.isSuccessful || response.body() == null) null
                            else {
                                ttl = 6 * 60 * 60 * 1000L
                                val result = Artwork(
                                    poster = selectArabicPosterPath(response.body()?.posters.orEmpty())
                                        ?.let { "https://image.tmdb.org/t/p/w500$it" },
                                    logo = selectArabicPosterPath(response.body()?.logos.orEmpty())
                                        ?.let { "https://image.tmdb.org/t/p/w500$it" }
                                )
                                synchronized(cache) { cache[canonicalKey] = Result(result, SystemClock.elapsedRealtime() + ttl) }
                                result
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
