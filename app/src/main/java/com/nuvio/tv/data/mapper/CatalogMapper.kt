package com.nuvio.tv.data.mapper

import com.nuvio.tv.data.remote.dto.MetaPreviewDto
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape

fun MetaPreviewDto.toDomainOrNull(catalogType: String, sourceAddonBaseUrl: String? = null): MetaPreview? {
    val resolvedId = id?.takeIf { it.isNotBlank() } ?: return null
    val resolvedName = name?.takeIf { it.isNotBlank() } ?: return null
    val resolvedType = type?.takeIf { it.isNotBlank() } ?: catalogType
    return MetaPreview(
        id = resolvedId,
        type = ContentType.fromString(resolvedType),
        rawType = resolvedType,
        name = resolvedName,
        poster = poster,
        posterShape = PosterShape.fromString(posterShape),
        background = background,
        logo = logo,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating?.toFloatOrNull(),
        genres = genres ?: emptyList(),
        runtime = runtime,
        status = status?.trim()?.takeIf { it.isNotBlank() },
        released = released,
        country = country,
        imdbId = imdbId?.takeIf { it.isNotBlank() } ?: (alternateImdbId as? String),
        slug = slug,
        landscapePoster = landscapePoster,
        rawPosterUrl = rawPosterUrl,
        director = coerceStringList(director),
        writer = coerceStringList(writer).ifEmpty { coerceStringList(writers) },
        links = links?.mapNotNull { it.toDomain() } ?: emptyList(),
        behaviorHints = mapBehaviorHints(behaviorHints),
        trailers = mapTrailers(trailers, trailerStreams),
        trailerYtIds = collectTrailerYtIds(trailers, trailerStreams),
        trailerUrls = collectTrailerUrls(trailers, trailerStreams),
        sourceAddonBaseUrl = sourceAddonBaseUrl,
        explicitTmdbId = explicitPositiveTmdbId(tmdbId) ?: explicitPositiveTmdbId(alternateTmdbId)
    )
}

/** Add-ons expose explicit TMDB ids as strings or JSON numbers. Never infer one
 * from an opaque item id or truncate a fractional number. */
internal fun explicitPositiveTmdbId(raw: Any?): Int? = when (raw) {
    is String -> raw.trim().removePrefix("tmdb:").toIntOrNull()?.takeIf { it > 0 }
    is Number -> raw.toDouble().let { n ->
        n.toInt().takeIf { it > 0 && n.isFinite() && it.toDouble() == n }
    }
    else -> null
}
