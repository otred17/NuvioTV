package com.nuvio.tv.core.mal

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape

internal const val TMDB_DISCOVERY_ID = "filmr.tmdb.discovery"
internal const val TMDB_DISCOVERY_BASE = "filmr://catalog/tmdb-discovery"

internal enum class TmdbDiscoveryList(
    val catalogId: String, val movie: Boolean, val titleRes: Int,
    val endpoint: String, val ranked: Boolean = false
) {
    TRENDING_MOVIES("tmdb_trending_movies", true, R.string.discovery_trending_movies, "trending", true),
    TRENDING_SERIES("tmdb_trending_series", false, R.string.discovery_trending_series, "trending", true),
    NOW_PLAYING("tmdb_now_playing", true, R.string.discovery_now_playing, "now_playing"),
    ON_AIR("tmdb_on_air", false, R.string.discovery_on_air, "on_the_air"),
    TOP_MOVIES("tmdb_top_movies", true, R.string.discovery_top_movies, "top_rated"),
    TOP_SERIES("tmdb_top_series", false, R.string.discovery_top_series, "top_rated");

    val type: ContentType get() = if (movie) ContentType.MOVIE else ContentType.SERIES
    val kind: String get() = if (movie) "movie" else "tv"
}

internal fun isTmdbDiscoveryCatalog(addonId: String, baseUrl: String): Boolean =
    addonId == TMDB_DISCOVERY_ID && baseUrl.trimEnd('/') == TMDB_DISCOVERY_BASE

internal fun isRankedDiscoveryCatalog(catalogId: String?): Boolean =
    isRankedMalCatalog(catalogId) || TmdbDiscoveryList.entries.any { it.catalogId == catalogId && it.ranked }

internal fun isCuratedHomeCatalog(addonId: String?): Boolean =
    addonId == TMDB_DISCOVERY_ID || addonId == MAL_ADDON_ID || addonId == MAL_FALLBACK_ID

/** New built-in lists start at the top once; subsequently respect saved user placement. */
internal fun prioritizeNewDiscoveryRows(defaultKeys: List<String>, savedKeys: List<String>): List<String> {
    val virtual = defaultKeys.filter { it.startsWith(TMDB_DISCOVERY_ID + "_") }
    if (virtual.isEmpty() || savedKeys.any { it in virtual }) return savedKeys + defaultKeys.filterNot { it in savedKeys }
    return virtual + savedKeys + defaultKeys.filterNot { it in virtual || it in savedKeys }
}

internal fun tmdbDiscoveryAddon(context: Context): Addon = Addon(
    id = TMDB_DISCOVERY_ID, name = "TMDB", version = "1", description = null,
    logo = null, baseUrl = TMDB_DISCOVERY_BASE,
    catalogs = TmdbDiscoveryList.entries.map { list ->
        CatalogDescriptor(
            id = list.catalogId, name = context.getString(list.titleRes), type = list.type,
            extra = if (list.ranked) emptyList() else listOf(CatalogExtra("skip")),
            pageSize = if (list.ranked) 10 else 20, showInHome = true, hasExplicitShowInHome = true
        )
    },
    types = listOf(ContentType.MOVIE, ContentType.SERIES), resources = emptyList()
)

/** Do not relabel lifetime popularity as daily trending; keep the exact upstream relative order. */
internal fun discoveryPreviews(entries: List<TmdbDiscoverResult>, list: TmdbDiscoveryList): List<MetaPreview> {
    fun image(path: String?, size: String): String? =
        path?.takeIf { it.startsWith("/") && !it.startsWith("//") }
            ?.let { "https://image.tmdb.org/t/p/" + size + it }
    val items = entries.mapNotNull { item ->
        if (item.id <= 0 || item.adult == true ||
            isJapaneseAnimation(item.genreIds, item.originalLanguage, item.originCountry)) return@mapNotNull null
        val name = (if (list.movie) item.title ?: item.originalTitle else item.name ?: item.originalName)
            ?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        MetaPreview(
            id = "tmdb:" + item.id, type = list.type, name = name,
            poster = image(item.posterPath, "w500"), posterShape = PosterShape.POSTER,
            background = image(item.backdropPath, "w1280"), logo = null,
            description = item.overview?.takeIf(String::isNotBlank),
            releaseInfo = (if (list.movie) item.releaseDate else item.firstAirDate)?.take(4),
            imdbRating = null, genres = emptyList(), language = item.originalLanguage,
            country = item.originCountry.joinToString(",").takeIf(String::isNotBlank),
            explicitTmdbId = item.id
        )
    }.distinctBy { it.id }
    return if (list.ranked) items.take(10) else items
}
