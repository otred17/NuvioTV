package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.AnimeSkipSettingsDataStore
import com.nuvio.tv.data.remote.api.AniSkipApi
import com.nuvio.tv.data.remote.api.AnimeSkipApi
import com.nuvio.tv.data.remote.api.AnimeSkipRequest
import com.nuvio.tv.data.remote.api.AnimeSkipEpisode
import com.nuvio.tv.data.remote.api.AnimeSkipTimestamp
import com.nuvio.tv.data.remote.api.IntroDbApi
import com.nuvio.tv.data.remote.api.IntroDbSegment
import com.nuvio.tv.data.remote.api.IntroDbSegmentsResponse
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

data class SkipInterval(
    val startTime: Double, // seconds
    val endTime: Double,   // seconds
    val type: String,      // intro/op, recap, outro/ed, movie-credits, post-credits
    val provider: String   // "introdb", "aniskip", "animeskip"
)

internal fun IntroDbSegmentsResponse.toSkipIntervals(movie: Boolean): List<SkipInterval> {
    if (!movie) return listOfNotNull(
        intro.toSkipIntervalOrNull("intro"),
        recap.toSkipIntervalOrNull("recap"),
        outro.toSkipIntervalOrNull("outro")
    )
    val credits = outro.toSkipIntervalOrNull("movie-credits")
    val scene = postCredits.toSkipIntervalOrNull("post-credits")
    // Skipping credits must not also skip the post-credits scene.
    val safeCredits = if (credits != null && scene != null &&
        scene.startTime < credits.endTime && scene.endTime > credits.startTime
    ) {
        credits.copy(endTime = scene.startTime).takeIf { it.endTime > it.startTime }
    } else credits
    return listOfNotNull(safeCredits, scene)
}

private fun IntroDbSegment?.toSkipIntervalOrNull(type: String): SkipInterval? {
    if (this == null) return null
    val start = startSec ?: startMs?.let { it / 1000.0 } ?: return null
    val end = endSec ?: endMs?.let { it / 1000.0 } ?: return null
    if (!start.isFinite() || !end.isFinite() || start < 0 || end <= start) return null
    return SkipInterval(startTime = start, endTime = end, type = type, provider = "introdb")
}

@Singleton
class SkipIntroRepository @Inject constructor(
    private val introDbApi: IntroDbApi,
    private val aniSkipApi: AniSkipApi,
    private val animeSkipApi: AnimeSkipApi,
    private val simklResolver: SimklIdResolver,
    private val animeSkipSettingsDataStore: AnimeSkipSettingsDataStore,
    private val tmdbService: TmdbService
) {
    private val cache = object : LinkedHashMap<String, List<SkipInterval>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SkipInterval>>?): Boolean = size > 256
    }
    private fun cached(key: String): List<SkipInterval>? = synchronized(cache) { cache[key] }
    private fun rememberIntervals(key: String, intervals: List<SkipInterval>) {
        if (intervals.isNotEmpty()) synchronized(cache) { cache[key] = intervals }
    }
    private val animeSkipShowIdCache = ConcurrentHashMap<String, String>()
    private val introDbConfigured = BuildConfig.INTRODB_API_URL.isNotEmpty()

    suspend fun getMovieSkipIntervals(contentId: String?, videoId: String? = null): List<SkipInterval> {
        if (!introDbConfigured) return emptyList()
        val ids = listOfNotNull(contentId, videoId).distinct()
        val imdbId = ids.firstNotNullOfOrNull { id ->
            id.substringBefore(':').takeIf { it.matches(Regex("tt[0-9]+")) }
        } ?: ids.firstNotNullOfOrNull { id ->
            val parts = id.split(':')
            val value = parts.getOrNull(1) ?: return@firstNotNullOfOrNull null
            when (parts[0]) {
                "tmdb" -> value.toIntOrNull()?.let { tmdbService.tmdbToImdb(it, "movie") }
                "mal", "kitsu" -> simklResolver.resolveIds(parts[0], value)?.imdb
                else -> null
            }
        } ?: return emptyList()
        val key = "movie:$imdbId"
        cached(key)?.let { return it }
        return fetchFromIntroDb(imdbId, isMovie = true).also { rememberIntervals(key, it) }
    }

    /**
     * Standard path for IMDB-identified content.
     */
    suspend fun getSkipIntervals(imdbId: String?, season: Int, episode: Int): List<SkipInterval> = coroutineScope {
        if (imdbId == null || season <= 0 || episode <= 0) return@coroutineScope emptyList()
        val cacheKey = "$imdbId:$season:$episode"
        cached(cacheKey)?.let { return@coroutineScope it }

        val introDbDeferred = async {
            if (introDbConfigured) withTimeoutOrNull(4_000L) { fetchFromIntroDb(imdbId, season, episode) }.orEmpty() else emptyList()
        }
        // Resolve IMDB -> season-specific MAL/AniList via Simkl episode mapping
        val simklIdsDeferred = async { withTimeoutOrNull(3_500L) { simklResolver.resolveIdsForImdbEpisode(imdbId, season, episode) } }
        val simklIds = simklIdsDeferred.await()
        val malId = simklIds?.mal
        val anilistId = simklIds?.anilist

        // Remap the TVDB episode number to the anime-entry-local episode number.
        // When the resolved entry owns a specific TVDB season, its episode mapping
        // tells us which anime episode corresponds to the requested TVDB episode.
        val animeEpisode = if (simklIds != null) {
            val mapping = withTimeoutOrNull(2_500L) { simklResolver.getEpisodeMapping(simklIds.simklId, simklIds.type) }.orEmpty()
            mapping.firstOrNull { it.tvdbSeason == season && it.tvdbEpisode == episode }
                ?.animeEpisode
                ?: episode
        } else episode

        val aniSkipDeferred = async {
            if (malId != null) withTimeoutOrNull(3_000L) { fetchFromAniSkip(malId, animeEpisode) }.orEmpty() else emptyList()
        }
        val animeSkipDeferred = async {
            if (anilistId != null) withTimeoutOrNull(3_000L) { fetchFromAnimeSkip(anilistId, animeEpisode, season = null) }.orEmpty() else emptyList()
        }

        return@coroutineScope mergeByPriority(
            introDbDeferred.await(),
            aniSkipDeferred.await(),
            animeSkipDeferred.await()
        ).also { rememberIntervals(cacheKey, it) }
    }

    suspend fun getSkipIntervalsForMal(
        malId: String,
        episode: Int,
        imdbId: String? = null,
        imdbSeason: Int? = null,
        imdbEpisode: Int? = null
    ): List<SkipInterval> = coroutineScope {
        val cacheKey = "mal:$malId:$episode"
        cached(cacheKey)?.let { return@coroutineScope it }

        val aniSkipDeferred = async { withTimeoutOrNull(3_000L) { fetchFromAniSkip(malId, episode) }.orEmpty() }

        val simklIdsDeferred = async { withTimeoutOrNull(3_500L) { simklResolver.resolveIds("mal", malId) } }
        val simklIds = simklIdsDeferred.await()
        val resolvedImdbId = imdbId ?: simklIds?.imdb

        val tvdbDeferred = async {
            if (introDbConfigured && resolvedImdbId != null && imdbSeason == null && simklIds != null) {
                withTimeoutOrNull(2_500L) { simklResolver.resolveEpisodeTvdb("mal", malId, episode) }
            } else null
        }

        // Anime-Skip only needs the AniList id, so it must not depend on the IntroDB episode mapping.
        val anilistId = simklIds?.anilist
        val animeSkipDeferred = async {
            if (anilistId != null) withTimeoutOrNull(3_000L) { fetchFromAnimeSkip(anilistId, episode, season = null) }.orEmpty() else emptyList()
        }

        var introDb = emptyList<SkipInterval>()
        if (resolvedImdbId != null && introDbConfigured) {
            val tvdb = tvdbDeferred.await()
            val introDbSeason = imdbSeason ?: tvdb?.first
            if (introDbSeason != null) {
                val introDbEpisode = imdbEpisode ?: tvdb?.second ?: episode
                introDb = withTimeoutOrNull(4_000L) { fetchFromIntroDb(resolvedImdbId, introDbSeason, introDbEpisode) }.orEmpty()
            }
        }

        return@coroutineScope mergeByPriority(introDb, aniSkipDeferred.await(), animeSkipDeferred.await())
            .also { rememberIntervals(cacheKey, it) }
    }

    suspend fun getSkipIntervalsForKitsu(
        kitsuId: String,
        episode: Int,
        imdbId: String? = null,
        imdbSeason: Int? = null,
        imdbEpisode: Int? = null
    ): List<SkipInterval> = coroutineScope {
        val cacheKey = "kitsu:$kitsuId:$episode"
        cached(cacheKey)?.let { return@coroutineScope it }

        // Resolve all IDs via Simkl
        val simklIdsDeferred = async { withTimeoutOrNull(3_500L) { simklResolver.resolveIds("kitsu", kitsuId) } }
        val simklIds = simklIdsDeferred.await()
        val malIdStr = simklIds?.mal
        val resolvedImdbId = imdbId ?: simklIds?.imdb

        val aniSkipDeferred = async {
            if (malIdStr != null) withTimeoutOrNull(3_000L) { fetchFromAniSkip(malIdStr, episode) }.orEmpty() else emptyList()
        }

        val tvdbDeferred = async {
            if (introDbConfigured && resolvedImdbId != null && imdbSeason == null && simklIds != null) {
                withTimeoutOrNull(2_500L) { simklResolver.resolveEpisodeTvdb("kitsu", kitsuId, episode) }
            } else null
        }

        // Anime-Skip only needs the AniList id, so it must not depend on the IntroDB episode mapping.
        val anilistId = simklIds?.anilist
        val animeSkipDeferred = async {
            if (anilistId != null) withTimeoutOrNull(3_000L) { fetchFromAnimeSkip(anilistId, episode, season = null) }.orEmpty() else emptyList()
        }

        var introDb = emptyList<SkipInterval>()
        if (resolvedImdbId != null && introDbConfigured) {
            val tvdb = tvdbDeferred.await()
            val introDbSeason = imdbSeason ?: tvdb?.first
            if (introDbSeason != null) {
                val introDbEpisode = imdbEpisode ?: tvdb?.second ?: episode
                introDb = withTimeoutOrNull(4_000L) { fetchFromIntroDb(resolvedImdbId, introDbSeason, introDbEpisode) }.orEmpty()
            }
        }

        return@coroutineScope mergeByPriority(introDb, aniSkipDeferred.await(), animeSkipDeferred.await())
            .also { rememberIntervals(cacheKey, it) }
    }

    /**
     * Merge provider results into one best-of: fill each segment category (opening / ending /
     * recap) from the highest-priority provider that has it. Arguments MUST be passed in priority
     * order (IntroDB, then AniSkip, then Anime-Skip as fallback),
     * so a partial result from one provider never shadows a complete segment from another.
     */
    private fun mergeByPriority(vararg providerResults: List<SkipInterval>): List<SkipInterval> {
        val chosen = LinkedHashMap<String, SkipInterval>()
        for (result in providerResults) {
            for (interval in result) {
                val category = segmentCategory(interval.type) ?: continue
                if (!interval.isUsableSkipInterval()) continue
                chosen.putIfAbsent(category, interval)
            }
        }
        return chosen.values.toList()
    }

    private suspend fun fetchFromIntroDb(
        imdbId: String,
        season: Int? = null,
        episode: Int? = null,
        isMovie: Boolean = false
    ): List<SkipInterval> {
        return try {
            val response = introDbApi.getSegments(imdbId, season, episode, true.takeIf { isMovie })
            if (response.isSuccessful && response.body() != null) {
                response.body()!!.toSkipIntervals(isMovie)
            } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("SkipIntro", "IntroDB: no data for $imdbId S${season}E${episode}")
            emptyList()
        }
    }

    private suspend fun fetchFromAniSkip(malId: String, episode: Int): List<SkipInterval> {
        return try {
            val types = listOf("op", "ed", "recap", "mixed-op", "mixed-ed")
            val response = aniSkipApi.getSkipTimes(malId, episode, types)
            if (response.isSuccessful && response.body()?.found == true) {
                response.body()!!.results?.map { result ->
                    SkipInterval(
                        startTime = result.interval.startTime,
                        endTime = result.interval.endTime,
                        type = result.skipType,
                        provider = "aniskip"
                    )
                } ?: emptyList()
            } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("SkipIntro", "AniSkip: no data for MAL $malId ep $episode")
            emptyList()
        }
    }

    // season: null when anilistId is season-specific; pass season number when using fallback ID
    private suspend fun fetchFromAnimeSkip(anilistId: String, episode: Int, season: Int?): List<SkipInterval> {
        val clientId = animeSkipSettingsDataStore.clientId.firstOrNull()?.trim()
        if (clientId.isNullOrBlank()) return emptyList()
        val enabled = animeSkipSettingsDataStore.enabled.firstOrNull() ?: false
        if (!enabled) return emptyList()
        return try {
            val showIds = resolveAnimeSkipShowIds(anilistId, clientId)
            if (showIds.isEmpty()) return emptyList()

            for (showId in showIds) {
                val episodesResponse = animeSkipApi.query(
                    clientId = clientId,
                    body = AnimeSkipRequest(
                        query = "{ findEpisodesByShowId(showId: \"$showId\") { season number baseDuration timestamps { at type { name } } } }"
                    )
                )
                if (!episodesResponse.isSuccessful) continue

                val episodes = episodesResponse.body()?.data?.findEpisodesByShowId ?: continue
                val result = episodes
                    .filter { ep ->
                        ep.number?.toIntOrNull() == episode &&
                            (season == null || ep.season?.toIntOrNull() == season)
                    }
                    .bestAnimeSkipIntervals()
                if (result.isNotEmpty()) return result
            }
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("SkipIntro", "AnimeSkip: error for anilist $anilistId ep $episode: ${e.message}")
            emptyList()
        }
    }

    private suspend fun resolveAnimeSkipShowIds(anilistId: String, clientId: String): List<String> {
        animeSkipShowIdCache[anilistId]?.let { cached ->
            return if (cached == NO_ID) emptyList() else listOf(cached)
        }
        val showIds = try {
            animeSkipApi.query(
                clientId = clientId,
                body = AnimeSkipRequest(
                    query = "{ findShowsByExternalId(service: ANILIST, serviceId: \"$anilistId\") { id } }"
                )
            ).body()?.data?.findShowsByExternalId?.map { it.id } ?: emptyList()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
        if (showIds.size == 1) animeSkipShowIdCache[anilistId] = showIds[0]
        return showIds
    }

    companion object {
        private const val NO_ID = "__none__"
    }
}

/**
 * A show can hold several community entries for the same episode number, some of them incomplete.
 * Pick the entry covering the most segment categories (opening / ending / recap), then the one
 * with the most segments; on a tie the earlier entry wins.
 */
internal fun List<AnimeSkipEpisode>.bestAnimeSkipIntervals(): List<SkipInterval> =
    map { it.timestamps.orEmpty().toAnimeSkipIntervals(it.baseDuration) }
        .filter { it.isNotEmpty() }
        .maxWithOrNull(
            compareBy<List<SkipInterval>>(
                { intervals -> intervals.mapNotNull { segmentCategory(it.type) }.toSet().size },
                { it.size }
            )
        )
        .orEmpty()

/**
 * Anime-Skip timestamps only mark where a segment starts; each one ends where the next begins.
 * The last timestamp has no known end. Only an ending may run to the end of the episode, and only
 * when it starts in the second half of it (if the duration is known); an open-ended intro or recap
 * is dropped, since stretching it would skip the whole episode.
 */
internal fun List<AnimeSkipTimestamp>.toAnimeSkipIntervals(baseDuration: Double? = null): List<SkipInterval> {
    val sorted = sortedBy { it.at }
    return sorted.mapIndexedNotNull { i, ts ->
        val type = when (ts.type.name.lowercase()) {
            "intro", "new intro" -> "op"
            "credits", "new credits" -> "ed"
            "mixed intro" -> "mixed-op"
            "mixed credits" -> "mixed-ed"
            "recap" -> "recap"
            else -> return@mapIndexedNotNull null
        }
        val next = sorted.getOrNull(i + 1)
        val endTime = when {
            next != null -> next.at.takeIf { it > ts.at } ?: return@mapIndexedNotNull null
            segmentCategory(type) == "ending" && (baseDuration == null || ts.at >= baseDuration / 2) ->
                Double.MAX_VALUE
            else -> return@mapIndexedNotNull null
        }
        SkipInterval(startTime = ts.at, endTime = endTime, type = type, provider = "animeskip")
    }
}

internal fun segmentCategory(type: String): String? = when (type.lowercase()) {
    "intro", "op", "mixed-op" -> "opening"
    "outro", "ed", "mixed-ed", "credits", "ending" -> "ending"
    "recap" -> "recap"
    else -> null
}

/** Reject invalid data before it can move playback; only a known ending may be open-ended. */
internal fun SkipInterval.isUsableSkipInterval(): Boolean {
    if (!startTime.isFinite() || !endTime.isFinite() || startTime < 0 || endTime <= startTime) return false
    val category = segmentCategory(type)
    return when (category) {
        "opening", "recap" -> endTime - startTime <= 240.0
        "ending" -> true
        else -> false
    }
}
