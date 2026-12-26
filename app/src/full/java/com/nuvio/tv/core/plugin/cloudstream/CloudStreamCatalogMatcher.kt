package com.nuvio.tv.core.plugin.cloudstream

import java.text.Normalizer
import java.util.Locale

internal data class CloudStreamSeason(val number: Int, val count: Int?, val year: Int?, val name: String?)
internal data class CloudStreamCatalog(
    val titles: List<String>,
    val year: Int?,
    val seasons: List<CloudStreamSeason>,
    val originalLanguage: String? = null,
    val genreIds: Set<Int> = emptySet(),
    val originCountries: Set<String> = emptySet(),
    val originalTitle: String? = null
)
internal data class CloudStreamScope(val season: Int? = null, val part: Int? = null)
internal data class CloudStreamTitleMatch(val scope: CloudStreamScope, val score: Int)
internal data class CloudStreamEpisode(val season: Int?, val number: Int?)

internal object CloudStreamCatalogMatcher {
    private val seasonPattern = Regex("""(?iu)(?<![\p{L}\d])(?:season|temporada|s|الموسم|موسم)\s*0*(\d{1,3})(?![\p{L}\d])""")
    private val ordinalSeason = Regex("""(?iu)(?<!\d)(\d{1,3})(?:st|nd|rd|th)\s+season\b""")
    private val turkishPrefixSeason = Regex("""(?iu)(?<![\p{L}\d])sezon\s*0*(\d{1,3})(?![\p{L}\d])""")
    private val turkishSeason = Regex("""(?iu)(?<!\d)(\d{1,3})\.?\s+sezon\b""")
    private val japaneseSeason = Regex("""第\s*(\d{1,3})\s*期""")
    private val arabicOrdinals = listOf("الاول", "الثاني", "الثالث", "الرابع", "الخامس", "السادس", "السابع", "الثامن", "التاسع", "العاشر")
    private val arabicSeason = Regex("""(?:الموسم|موسم)\s+(${arabicOrdinals.joinToString("|")})(?!\p{L})""")
    private val partPattern = Regex("""(?iu)(?<![\p{L}\d])(?:part|parte|cour|الجزء|جزء)\s*0*(\d{1,2})(?![\p{L}\d])""")
    private val arabicPart = Regex("""(?:الجزء|جزء)\s+(${arabicOrdinals.joinToString("|")})(?!\p{L})""")
    private val yearSuffix = Regex("""\s*[(（](19\d{2}|20\d{2})[)）]\s*$""")
    private val languageTags = Regex("""(?iu)(?<!\p{L})(?:مترجم|مدبلج|انمي|مسلسل|فيلم|subbed|dubbed|arabic|latino|castellano|vostfr)(?!\p{L})""")

    private fun text(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace("\u0307", "").map { c ->
            val d = Character.digit(c, 10)
            when {
                d >= 0 -> ('0'.code + d).toChar()
                c in "أإآٱ" -> 'ا'
                c == 'ى' -> 'ي'
                else -> c
            }
        }.joinToString("").replace(Regex("[\u0640\u064B-\u065F\u0670]"), "")
    private fun normalized(value: String): String = text(value)
        .replace(languageTags, " ").replace(yearSuffix, "")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    private data class Parsed(val title: String, val season: Int?, val part: Int?, val valid: Boolean)
    private fun parse(value: String, turkish: Boolean = false): Parsed {
        var raw = text(value)
        val seasons = mutableSetOf<Int>()
        val parts = mutableSetOf<Int>()
        (listOf(seasonPattern, ordinalSeason, japaneseSeason) + if (turkish) listOf(turkishSeason, turkishPrefixSeason) else emptyList()).forEach { pattern ->
            pattern.findAll(raw).forEach { it.groupValues[1].toIntOrNull()?.let(seasons::add) }
            raw = raw.replace(pattern, " ")
        }
        arabicSeason.findAll(raw).forEach { seasons += arabicOrdinals.indexOf(it.groupValues[1]) + 1 }
        raw = raw.replace(arabicSeason, " ")
        partPattern.findAll(raw).forEach { it.groupValues[1].toIntOrNull()?.let(parts::add) }
        raw = raw.replace(partPattern, " ")
        arabicPart.findAll(raw).forEach { parts += arabicOrdinals.indexOf(it.groupValues[1]) + 1 }
        raw = raw.replace(arabicPart, " ")
        return Parsed(normalized(raw), seasons.singleOrNull(), parts.singleOrNull(),
            seasons.size <= 1 && parts.size <= 1 && parts.none { it <= 0 })
    }

    private fun matchKey(value: String, catalog: CloudStreamCatalog): String =
        if (isCloudStreamTurkish(catalog.originalLanguage)) value.map {
            when (it) { 'ç' -> 'c'; 'ğ' -> 'g'; 'ı' -> 'i'; 'ö' -> 'o'; 'ş' -> 's'; 'ü' -> 'u'; else -> it }
        }.joinToString("") else value

    fun baseTitles(catalog: CloudStreamCatalog): List<String> = catalog.titles
        .map(String::trim).filter(String::isNotEmpty).filter {
            val p = parse(it, isCloudStreamTurkish(catalog.originalLanguage))
            p.valid && p.season == null && p.part == null
        }.distinctBy(::normalized)

    fun matchTitle(candidate: String, candidateYear: Int?, catalog: CloudStreamCatalog,
                   requestedSeason: Int?, movie: Boolean): CloudStreamTitleMatch? {
        if (movie) {
            val name = matchKey(normalized(candidate), catalog)
            if (name.isEmpty() || catalog.titles.none { matchKey(normalized(it), catalog) == name }) return null
            if (candidateYear != null && catalog.year != null &&
                kotlin.math.abs(candidateYear - catalog.year) > 1) return null
            return CloudStreamTitleMatch(CloudStreamScope(), 50)
        }
        val parsed = parse(candidate, isCloudStreamTurkish(catalog.originalLanguage))
        if (!parsed.valid) return null
        val titles = baseTitles(catalog).map { matchKey(normalized(it), catalog) }.filter(String::isNotEmpty).toSet()
        if (titles.isEmpty()) return null
        var scope = parsed.season
        var base = matchKey(parsed.title, catalog)
        // Named seasons ("Final Season", for example) must be backed by TMDB,
        // and must be attached to a known title, not matched standalone.
        if (base !in titles) {
            val named = catalog.seasons.mapNotNull { s ->
                val suffix = s.name?.let { parse(it, isCloudStreamTurkish(catalog.originalLanguage)) }?.title?.let { matchKey(it, catalog) }?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                if (suffix in titles || !base.endsWith(" $suffix")) return@mapNotNull null
                val prefix = base.removeSuffix(" $suffix")
                if (prefix in titles) s.number to prefix else null
            }.distinct()
            val match = named.singleOrNull() ?: return null
            if (scope != null && scope != match.first) return null
            scope = match.first
            base = match.second
        }
        if (base !in titles || (movie && (scope != null || parsed.part != null))) return null
        if (scope != null && (requestedSeason == null || scope != requestedSeason)) return null
        if (parsed.part != null && scope == null) return null
        val expectedYear = if (scope == null) catalog.year else catalog.seasons.firstOrNull { it.number == scope }?.year
        if (candidateYear != null && expectedYear != null &&
            kotlin.math.abs(candidateYear - expectedYear) > 1 &&
            !(scope != null && candidateYear == catalog.year)) return null
        return CloudStreamTitleMatch(CloudStreamScope(scope, parsed.part),
            (if (scope != null) 100 else 50) + if (candidateYear != null && candidateYear == expectedYear) 10 else 0)
    }

    /** A reset-numbered Part 2 can be resolved only by an actual, unique episode title. */
    fun episodeTitleIndex(providerTitles: List<String?>, target: Int, titles: Map<Int, List<String>>): Int? {
        fun clean(title: String): String? {
            val value = normalized(title)
            if (value.length < 2 || value.all { it.isDigit() }) return null
            if (Regex("""(?iu)^(?:episode|ep|e|الحلقة|حلقة|episodio|chapter|第)\s*\d+(?:\s*話)?$""").matches(value)) return null
            return value
        }
        val targetNames = titles[target].orEmpty().mapNotNull(::clean).toSet()
        val otherNames = titles.filterKeys { it != target }.values.flatten().mapNotNull(::clean).toSet()
        val uniqueNames = targetNames - otherNames
        if (uniqueNames.isEmpty()) return null
        return providerTitles.indices.filter { i ->
            providerTitles[i]?.let(::clean)?.let { it in uniqueNames } == true
        }.singleOrNull()
    }

    fun absoluteNumber(season: Int, episode: Int, seasons: List<CloudStreamSeason>): Int? {
        if (season < 1 || episode < 1 || season > 1000) return null
        val counts = seasons.groupBy { it.number }
        val current = counts[season]?.singleOrNull()?.count ?: return null
        if (episode > current) return null
        var total = episode.toLong()
        for (previous in 1 until season) {
            val count = counts[previous]?.singleOrNull()?.count?.takeIf { it > 0 } ?: return null
            total += count
        }
        return total.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }

    fun relativeNumber(absolute: Int, seasons: List<CloudStreamSeason>): Pair<Int, Int>? {
        if (absolute < 1) return null
        var remaining = absolute
        val counts = seasons.groupBy { it.number }
        for (season in 1..1000) {
            val count = counts[season]?.singleOrNull()?.count?.takeIf { it > 0 } ?: return null
            if (remaining <= count) return season to remaining
            remaining -= count
        }
        return null
    }

    fun episodeIndex(entries: List<CloudStreamEpisode>, season: Int?, episode: Int?,
                     seasons: List<CloudStreamSeason>, scope: CloudStreamScope = CloudStreamScope(),
                     maxBroadcastEpisodes: Int? = null): Int? {
        val requested = episode?.takeIf { it > 0 } ?: return null
        if (entries.isEmpty()) return null
        val mapped = if (season == null) relativeNumber(requested, seasons) else null
        val targetSeason = season ?: mapped?.first
        val targetEpisode = if (season == null) mapped?.second ?: requested else requested
        if (scope.season != null && scope.season != targetSeason) return null
        val numbers = entries.mapNotNull { it.number }
        val flat = entries.all { it.season == null || it.season == 1 }
        val uniqueNumbers = numbers.size == entries.size && numbers.distinct().size == numbers.size
        // A flat provider list longer than the complete verified broadcast catalog
        // may use split episodes (e.g. a regional edit). Never guess its offset.
        if (maxBroadcastEpisodes != null && flat && scope.season == null && (entries.size > maxBroadcastEpisodes || numbers.any { it > maxBroadcastEpisodes })) return null
        val seasonCount = seasons.singleOrNull { it.number == targetSeason }?.count
        if (seasonCount != null && targetEpisode > seasonCount) return null
        // A reset-numbered later part is ambiguous; never map E1 of Part 2 to E1
        // of the season. A non-reset catalog may supply the actual season number.
        if ((scope.part ?: 1) > 1 && (!uniqueNumbers || numbers.minOrNull() == null || numbers.minOrNull()!! <= 1)) return null
        fun unique(predicate: (CloudStreamEpisode) -> Boolean): Int? =
            entries.indices.filter { predicate(entries[it]) }.singleOrNull()
        if (targetSeason != null && (!flat || targetSeason == 0 || targetSeason == 1)) {
            // A season-tagged catalog may still use absolute numbering. Recognize
            // it only when its range proves local numbering is impossible.
            if (targetSeason > 1 && seasonCount != null) {
                val group = entries.filter { it.season == targetSeason }.mapNotNull { it.number }
                val start = absoluteNumber(targetSeason, 1, seasons)
                val absolute = absoluteNumber(targetSeason, targetEpisode, seasons)
                if (start != null && absolute != null && group.any { it > seasonCount } &&
                    group.all { it >= start && it.toLong() < start.toLong() + seasonCount }) {
                    return unique { it.season == targetSeason && it.number == absolute }
                }
            }
            val exact = unique { it.season == targetSeason && it.number == targetEpisode }
            if (exact != null && (seasonCount == null ||
                entries.filter { it.season == targetSeason }.all { (it.number ?: 0) <= seasonCount })) return exact
        }
        if (!flat || !uniqueNumbers || targetSeason == 0) return null
        if (scope.season != null) {
            // A title explicitly scoped to this season can legitimately use S1
            // or omit season in its own catalog. It must fit the verified season.
            if (seasonCount != null && numbers.all { it in 1..seasonCount })
                return unique { it.number == targetEpisode }
            val scopedSeason = targetSeason ?: return null
            val absolute = absoluteNumber(scopedSeason, targetEpisode, seasons) ?: return null
            val start = absoluteNumber(scopedSeason, 1, seasons) ?: return null
            if (numbers.all { it >= start } && seasonCount != null &&
                numbers.all { it.toLong() < start.toLong() + seasonCount }) return unique { it.number == absolute }
            return null
        }
        if (targetSeason == null) {
            // Anime-tracker absolute request with only one flat catalog.
            return unique { it.number == requested }
        }
        if (targetSeason == 1) return unique { it.number == targetEpisode }
        val absolute = absoluteNumber(targetSeason, targetEpisode, seasons) ?: return null
        // Prove the flat list covers the preceding episodes, not just S1.E22.
        val numberSet = numbers.toHashSet()
        if (absolute > numbers.size || (1..absolute).any { it !in numberSet }) return null
        return unique { it.number == absolute }
    }
}
