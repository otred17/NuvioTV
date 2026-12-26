package com.nuvio.tv.core.plugin.cloudstream

internal const val CLOUDSTREAM_PARTIAL_DELAY_MS = 120L

/** Access under the link collection lock. One pending trailing flush per provider. */
internal class CloudStreamPartialGate {
    var publishedCount: Int = 0
        private set
    private var pending = false
    fun immediate(count: Int): Boolean = count == 1 && publishedCount == 0
    fun markPublished(count: Int) { publishedCount = count }
    fun requestFlush(): Boolean {
        if (pending) return false
        pending = true
        return true
    }
    fun flushStarted() { pending = false }
}

/** One cumulative snapshot for each active DEX request; no playback URL cache. */
internal class CloudStreamPartialReplay<T : Any> {
    private var latest: T? = null
    private val observers = linkedMapOf<Long, (T) -> Unit>()
    private var nextId = 0L

    @Synchronized
    fun publish(value: T) {
        latest = value
        // The callbacks are non-blocking channel offers. Snapshot the list to
        // permit a subscription to be removed without invalidating iteration.
        observers.values.toList().forEach { notify(it, value) }
    }

    @Synchronized
    fun subscribe(observer: (T) -> Unit): () -> Unit {
        val id = nextId++
        observers[id] = observer
        latest?.let { notify(observer, it) }
        return { synchronized(this) { observers.remove(id); Unit } }
    }

    private fun notify(observer: (T) -> Unit, value: T) {
        // A cancelled/closed UI collector must not interrupt another collector.
        try { observer(value) } catch (_: Exception) { }
    }
}

/** Choose a conservative DEX cap once per process; the global pool remains ten. */
internal fun cloudStreamParallelism(lowMemory: Boolean, totalRamMb: Long, memoryClassMb: Int, cores: Int): Int = when {
    lowMemory || totalRamMb <= 0 || memoryClassMb <= 0 || cores <= 2 -> 4
    totalRamMb < 1500 || memoryClassMb <= 128 -> 4
    totalRamMb < 2500 || memoryClassMb < 192 || cores < 4 -> 6
    totalRamMb < 3500 || memoryClassMb < 256 -> 8
    else -> 10
}

/** Metadata used only to schedule CloudStream providers, not to invent playback matches. */
internal data class CloudStreamRoute(val movie: Boolean, val anime: Boolean?, val turkish: Boolean)
internal data class CloudStreamProviderProfile(val types: Set<String>, val language: String?)

internal fun isCloudStreamTurkish(language: String?): Boolean =
    language?.trim()?.lowercase(java.util.Locale.ROOT)?.substringBefore('-') in setOf("tr", "tur", "turkish")

/** Prefer the original Turkish spelling on Turkish providers, Arabic aliases on Arabic providers.
 * Keep every alias as fallback and do not reorder non-Turkish catalog searches. */
internal fun cloudStreamSearchTitles(catalog: CloudStreamCatalog, titles: List<String>, language: String?): List<String> {
    if (!isCloudStreamTurkish(catalog.originalLanguage)) return titles
    val lang = language?.trim()?.lowercase(java.util.Locale.ROOT)?.substringBefore('-')
    val preferred = when {
        isCloudStreamTurkish(lang) -> catalog.originalTitle?.let { original ->
            titles.firstOrNull { it.equals(original.trim(), true) }
        }
        lang in setOf("ar", "ara", "arabic") -> titles.firstOrNull { it.any { c -> c in '\u0600'..'\u06FF' } }
        else -> null
    }
    return if (preferred == null) titles else listOf(preferred) + titles.filterNot { it == preferred }
}

internal fun cloudStreamRoute(mediaType: String, catalog: CloudStreamCatalog?): CloudStreamRoute {
    val language = catalog?.originalLanguage?.lowercase(java.util.Locale.ROOT)
    val genres = catalog?.genreIds.orEmpty()
    val anime = when {
        genres.isEmpty() -> null
        16 !in genres -> false
        language in setOf("ja", "zh", "ko") || catalog?.originCountries.orEmpty().any { it.equals("JP", true) } -> true
        else -> null // non-Japanese animation is not automatically anime or live action
    }
    return CloudStreamRoute(mediaType.equals("movie", true), anime,
        isCloudStreamTurkish(language) || catalog?.originCountries.orEmpty().any { it.equals("TR", true) })
}

private val animeTypes = setOf("anime", "animemovie", "ova")
private val movieTypes = setOf("movie", "animemovie", "documentary", "torrent", "video")
private val episodeTypes = setOf("tvseries", "anime", "ova", "cartoon", "asiandrama")

/** Reject only a declared, unambiguous incompatibility; old/unknown declarations can still work. */
internal fun cloudStreamRouteCompatible(route: CloudStreamRoute, types: Set<String>): Boolean {
    val known = types.map { it.lowercase(java.util.Locale.ROOT) }.toSet()
    if (known.isEmpty()) return true
    if (route.anime == false && known.all { it in animeTypes }) return false
    if (route.movie && known.all { it in episodeTypes }) return false
    if (!route.movie && known.all { it in movieTypes } && "documentary" !in known) return false
    return true
}

/** Language and explicit descriptions are a priority hint, not proof of origin or exclusivity. */
internal fun cloudStreamSpecialist(
    route: CloudStreamRoute, name: String, description: String, profile: CloudStreamProviderProfile?
): Boolean {
    val types = profile?.types.orEmpty().map { it.lowercase(java.util.Locale.ROOT) }.toSet()
    if (!cloudStreamRouteCompatible(route, types)) return false
    val hint = (name + " " + description).take(600)
    val animeHint = Regex("""(?iu)(?:\banime\b|أنمي|انمي|أنيمي)""").containsMatchIn(hint)
    val turkishHint = Regex("""(?iu)(?:\bturkish\b|\btürk\b|\bdizi\b|تركي|تركية)""").containsMatchIn(hint)
    if (route.anime == true) return (types.isNotEmpty() && types.all { it in animeTypes }) || animeHint
    if (route.turkish && route.anime != true) return turkishHint || isCloudStreamTurkish(profile?.language)
    // Do not infer a specialism from a mixed provider's name or an ambiguous type.
    if (route.anime == null || types.isEmpty()) return false
    return if (route.movie) types.all { it == "movie" }
        else types.all { it == "tvseries" || it == "asiandrama" }
}

/** Stable priority, never a filter: all compatible providers are retained. */
internal fun <T> cloudStreamPriorityOrder(items: List<T>, preferred: (T) -> Boolean): List<T> {
    val (first, rest) = items.partition(preferred)
    return first + rest
}
