package com.nuvio.tv.data.repository

/** Public watch-page links only; never infer a stream URL, quality or track availability. */
internal object OfficialTurkishCatalog {
    const val SHOW_TV = "https://www.showtv.com.tr/dizi/tanitim/cukur/2076"
    const val SHAHID = "https://shahid.mbc.net/ar/series/the-pit/series-891580"
    private val seasonCounts = listOf(33, 34, 25, 39)
    // Original broadcast numbering, independently verified against Show TV page titles.
    private val episodes = mapOf(
        1 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-1-bolum-1-izle/44178",
        33 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-1-bolum-33-izle/59998",
        34 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-2-bolum-34-izle/63256",
        67 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-2-bolum-67-izle/78718",
        68 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-3-bolum-68-izle/83298",
        93 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-4-bolum-93-izle/89375",
        125 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-4-bolum-125-izle/95343",
        131 to "https://www.showtv.com.tr/dizi/tum_bolumler/cukur-sezon-4-bolum-131-izle/96610"
    )
    private val identity = Regex("""(?:tt7431994|tmdb:74823)(?::([1-9][0-9]*):([1-9][0-9]*))?""", RegexOption.IGNORE_CASE)
    data class Match(val absolute: Int, val exactShowTvUrl: String?)
    fun match(type: String, id: String, season: Int?, episode: Int?): Match? {
        if (!type.equals("series", true) && !type.equals("tv", true)) return null
        val parsed = identity.matchEntire(id) ?: return null
        val embeddedSeason = parsed.groupValues[1].toIntOrNull()
        val embeddedEpisode = parsed.groupValues[2].toIntOrNull()
        if (parsed.groupValues[1].isNotEmpty() && (embeddedSeason == null || embeddedEpisode == null)) return null
        if (embeddedSeason != null && season != null && embeddedSeason != season) return null
        if (embeddedEpisode != null && episode != null && embeddedEpisode != episode) return null
        val s = embeddedSeason ?: season ?: return null
        val e = embeddedEpisode ?: episode ?: return null
        if (s !in 1..seasonCounts.size || e !in 1..seasonCounts[s - 1]) return null
        val absolute = seasonCounts.take(s - 1).sum() + e
        return Match(absolute, episodes[absolute])
    }
    private val officialVideos = mapOf(1 to "v17q8aLduHE", 3 to "lJ0wy9do0GY")
    fun embeddedUrl(match: Match): String? =
        officialVideos[match.absolute]?.let { "https://www.youtube.com/embed/$it" }

    fun isEmbeddedUrl(url: String): Boolean =
        officialVideos.values.any { url == "https://www.youtube.com/embed/$it" }

    fun isWatchUrl(url: String): Boolean = url == SHOW_TV || url == SHAHID || url in episodes.values
}
