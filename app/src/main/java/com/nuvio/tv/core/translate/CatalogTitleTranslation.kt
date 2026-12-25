package com.nuvio.tv.core.translate

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

// Catalogue headings and media types have specific meanings that general-purpose
// translation can lose. Never translate an already-localized type together with a heading.
private val catalogueHeadings = mapOf(
    "all time popular" to "الأكثر شعبية على الإطلاق",
    "all time popular anilist" to "الأكثر شعبية على AniList",
    "popular" to "الأكثر شعبية",
    "most popular" to "الأكثر شعبية",
    "featured" to "مختارات",
    "trending" to "الأكثر رواجًا",
    "top rated" to "الأعلى تقييمًا",
    "top-rated" to "الأعلى تقييمًا",
    "new releases" to "إصدارات جديدة",
    "recently added" to "المضافة مؤخرًا",
    "latest" to "الأحدث",
    "recommended" to "مقترحات",
    "recommendations" to "مقترحات",
    "netflix movies" to "أفلام نتفلكس",
    "netflix series" to "مسلسلات نتفلكس",
    "netflix tv shows" to "مسلسلات نتفلكس",
    "movies now playing" to "الأفلام التي تُعرض الآن",
    "series on the air" to "المسلسلات التي تُعرض الآن",
    "top rated movies" to "أعلى الأفلام تقييماً",
    "top rated series" to "أعلى المسلسلات تقييماً",
    "popular movies" to "الأفلام الأكثر شعبية",
    "popular series" to "المسلسلات الأكثر شعبية",
    "popular tv shows" to "المسلسلات الأكثر شعبية",
    "featured movies" to "أفلام مختارة",
    "featured series" to "مسلسلات مختارة",
    "trending movies" to "الأفلام الأكثر رواجًا",
    "trending series" to "المسلسلات الأكثر رواجًا",
    "new movies" to "أفلام جديدة",
    "new series" to "مسلسلات جديدة",
    "new" to "جديد",
    "upcoming" to "قريبًا",
    "now playing" to "يعرض الآن",
    "on the air" to "يعرض الآن",
    "movies" to "أفلام",
    "series" to "مسلسلات",
    "tv shows" to "مسلسلات",
    "anime" to "أنمي",
    "documentaries" to "أفلام وثائقية"
)

private val catalogueTypes = mapOf(
    "movie" to "فيلم", "movies" to "أفلام",
    "film" to "فيلم", "films" to "أفلام",
    "series" to "مسلسل", "tv" to "مسلسل",
    "tv show" to "مسلسل", "tv shows" to "مسلسلات",
    "فيلم" to "فيلم", "أفلام" to "أفلام",
    "مسلسل" to "مسلسل", "مسلسلات" to "مسلسلات"
)

internal data class CatalogueTitleParts(val heading: String, val type: String?) {
    fun withHeading(translatedHeading: String): String =
        if (type == null) translatedHeading else "$translatedHeading - $type"
}

internal fun splitCatalogueTitle(title: String): CatalogueTitleParts {
    val separator = title.lastIndexOf(" - ")
    if (separator <= 0) return CatalogueTitleParts(title, null)
    val heading = title.substring(0, separator).trim()
    val type = catalogueTypes[title.substring(separator + 3).trim().lowercase(Locale.ROOT)]
    return if (heading.isNotEmpty() && type != null) CatalogueTitleParts(heading, type)
    else CatalogueTitleParts(title, null)
}

internal fun knownCatalogueHeading(heading: String): String? =
    catalogueHeadings[heading.trim().lowercase(Locale.ROOT)]

internal fun localizeCatalogueTitle(title: String): String {
    val parts = splitCatalogueTitle(title)
    // Unknown catalogue names may be proper names or user-defined labels.
    // Preserve them rather than asking a machine translator to guess.
    val noun = when (parts.type) {
        "فيلم", "أفلام" -> "الأفلام"
        "مسلسل", "مسلسلات" -> "المسلسلات"
        else -> null
    }
    if (noun != null) {
        val plural = noun.removePrefix("ال")
        when (parts.heading.trim().lowercase(Locale.ROOT)) {
            "trending", "الأكثر رواجًا", "الأكثر رواجاً" -> return "$noun الرائجة الآن"
            "popular", "most popular", "الأكثر شعبية" -> return "$noun الأكثر شعبية"
            "all time popular", "الأكثر شعبية على الإطلاق" -> return "$noun الأكثر شعبية على الإطلاق"
            "top rated", "top-rated", "الأعلى تقييمًا", "الأعلى تقييماً" -> return "أعلى $noun تقييماً"
            "now playing", "on the air", "يعرض الآن" -> return "$noun التي تُعرض الآن"
            "featured", "مختارات" -> return "$plural مختارة"
            "new releases", "new", "إصدارات جديدة" -> return "$plural جديدة"
            "recently added", "المضافة مؤخرًا" -> return "$noun المضافة مؤخرًا"
            "latest", "الأحدث" -> return "أحدث $noun"
            "upcoming", "قريبًا" -> return "$noun القادمة قريبًا"
            "netflix", "نتفلكس", "نتفليكس" -> return "$plural نتفلكس"
        }
    }
    return parts.withHeading(knownCatalogueHeading(parts.heading) ?: parts.heading)
}

@Composable
fun rememberTranslatedCatalogTitle(title: String): String {
    AutoTranslator.ensureInit(LocalContext.current)
    if (!AutoTranslator.enabled) return title
    return localizeCatalogueTitle(title)
}
