package com.nuvio.tv.core.plugin.cloudstream

import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.data.remote.api.TmdbApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Separate bounded cache: never triggers image, credit, or trailer requests. */
@Singleton
class CloudStreamIdentityLookup @Inject constructor(
    private val api: TmdbApi,
    private val tmdb: TmdbService,
    private val metadata: TmdbMetadataService
) {
    private data class Cached(val value: CloudStreamCatalog?, val expires: Long)
    private val locks = Array(32) { Mutex() }
    private val cache = object : LinkedHashMap<String, Cached>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?): Boolean = size > 128
    }

    // Read the existing identity cache without adding another network wait.
    internal fun cached(id: String, mediaType: String): CloudStreamCatalog? {
        val number = id.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val key = "${if (mediaType.equals("movie", true)) "movie" else "tv"}:$number"
        val now = android.os.SystemClock.elapsedRealtime()
        return synchronized(cache) { cache[key]?.takeIf { it.expires > now }?.value }
    }

    internal suspend fun get(id: String, mediaType: String): CloudStreamCatalog? {
        val number = id.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val movie = mediaType.equals("movie", true)
        val key = "${if (movie) "movie" else "tv"}:$number"
        return locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            val now = android.os.SystemClock.elapsedRealtime()
            synchronized(cache) { cache[key]?.takeIf { it.expires > now } }?.let { return@withLock it.value }
            val result = try {
                withTimeoutOrNull(12_000L) {
                    val response = api.getCloudStreamIdentity(if (movie) "movie" else "tv", number, tmdb.apiKey())
                    val body = response.body()?.takeIf { response.isSuccessful && it.id == number }
                        ?: return@withTimeoutOrNull null
                    val aliases = buildList {
                        add(body.name ?: body.title)
                        val translations = body.translations?.entries.orEmpty()
                        val arabic = translations.filter { it.language == "ar" }
                            .mapNotNull { it.data?.name ?: it.data?.title }.filter { it.isNotBlank() }
                        add(arabic.firstOrNull())
                        add(body.originalName ?: body.originalTitle)
                        addAll(arabic.drop(1))
                        translations.filter { it.language == "en" }.forEach { add(it.data?.name ?: it.data?.title) }
                        val titles = body.alternativeTitles
                        (titles?.tvTitles ?: titles?.movieTitles).orEmpty().forEach { add(it.title) }
                    }.filterNotNull().map(String::trim).filter(String::isNotEmpty).distinct()
                    if (aliases.isEmpty()) return@withTimeoutOrNull null
                    CloudStreamCatalog(aliases, (body.firstAirDate ?: body.releaseDate)?.take(4)?.toIntOrNull(),
                        body.seasons.orEmpty().mapNotNull {
                            CloudStreamSeason(it.number ?: return@mapNotNull null, it.count, it.airDate?.take(4)?.toIntOrNull(), it.name)
                        }, body.originalLanguage, body.genres.orEmpty().map { it.id }.toSet(),
                        body.originCountries.orEmpty().toSet(), body.originalName ?: body.originalTitle)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
            synchronized(cache) {
                cache[key] = Cached(result, now + if (result == null) 15_000L else 600_000L)
            }
            result
        }
    }

    /** Only needed for a verified split-season page with local episode numbering. */
    internal suspend fun episodeTitles(id: String, season: Int, language: String?): Map<Int, List<String>> {
        if (season <= 0 || id.toIntOrNull() == null) return emptyMap()
        val languages = (listOf("en", "ar") + listOfNotNull(language)).distinct()
        val all = withTimeoutOrNull(12_000L) {
            coroutineScope {
                languages.map { lang ->
                    async {
                        try {
                            metadata.fetchEpisodeEnrichment(id, listOf(season), lang)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyMap()
                        }
                    }
                }.awaitAll()
            }
        } ?: return emptyMap()
        return all.flatMap { map -> map.entries.mapNotNull { (key, value) ->
            value.title?.takeIf { it.isNotBlank() }?.let { key.second to it }
        } }.groupBy({ it.first }, { it.second })
    }
}
