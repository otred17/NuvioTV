package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Local, opt-in, HTTPS sources implementing a public stream JSON API. */
internal object WebsiteStreams {
    fun preferences(context: Context) = context.getSharedPreferences("filmr_public_websites", 0)
    private const val PRESETS_MARKER = "__filmr_default_roots_20261224"
    private val initialSites = linkedMapOf(
        "Fasel" to "https://web12236x.faselhdx.buzz/main",
        "Anime4Up" to "https://4l.whkz7j5.shop/",
        "WitAnime" to "https://witanime.site/",
        "Qeseh" to "https://qeseh.net/",
        "TopCinema" to "https://web6.topcinema.fan/"
    )

    internal fun missingPresets(existing: Map<String, String>): Map<String, String> {
        val occupied = existing.keys.toMutableSet()
        val addresses = existing.values.map { it.removePrefix("page|").trimEnd('/') }.toSet()
        return buildMap {
            for ((label, address) in initialSites) {
                if (address.trimEnd('/') in addresses) continue
                var key = label
                var suffix = 2
                while (occupied.any { it.equals(key, true) }) key = "$label (${suffix++})"
                occupied.add(key)
                put(key, "page|$address")
            }
        }
    }

    @Synchronized
    fun saved(context: Context): Map<String, String> {
        val prefs = preferences(context)
        if (com.nuvio.tv.BuildConfig.FLAVOR == "full" && !prefs.contains(PRESETS_MARKER)) {
            val old = prefs.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()
            val edit = prefs.edit()
            missingPresets(old).forEach { (key, value) -> edit.putString(key, value) }
            // Same transaction as the inserts so intentionally removed entries stay removed.
            edit.putBoolean(PRESETS_MARKER, true).apply()
        }
        return prefs.all
        .mapNotNull { (name, value) -> (value as? String)?.let { name to it } }
        .sortedBy { it.first }.take(13).toMap()
    }

    fun publicUrl(raw: String): okhttp3.HttpUrl? = raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            '.' in it.host && !it.host.trimEnd('.').endsWith(".local") && !it.host.trimEnd('.').endsWith(".localhost") &&
            !it.host.all { c -> c.isDigit() || c == '.' } && ':' !in it.host && raw.length <= 4096
    }

    fun base(raw: String): String? = publicUrl(raw.trim())?.takeIf {
        it.query == null && it.fragment == null
    }?.toString()?.trimEnd('/')?.removeSuffix("/manifest.json")

    fun endpoint(raw: String, type: String, id: String): String? {
        val t = if (type.equals("tv", true)) "series" else type.lowercase(java.util.Locale.ROOT)
        if (t !in setOf("movie", "series") || id.isBlank() || id.length > 250) return null
        if (t == "series" && !isEpisodeId(id)) return null
        return base(raw)?.toHttpUrlOrNull()?.newBuilder()?.addPathSegment("stream")
            ?.addPathSegment(t)?.addPathSegment("$id.json")?.build()?.toString()
    }

    // Kitsu uses an absolute episode ID, IMDb uses season and episode.
    internal fun isEpisodeId(id: String): Boolean =
        Regex("tt[0-9]+:[0-9]+:[1-9][0-9]*").matches(id) ||
            Regex("kitsu:[0-9]+:[1-9][0-9]*", RegexOption.IGNORE_CASE).matches(id) ||
            Regex(".+:[0-9]+:[1-9][0-9]*").matches(id)

    internal fun hasStreamResource(manifest: JSONObject): Boolean {
        val resources = manifest.optJSONArray("resources") ?: return false
        return (0 until resources.length()).any { i ->
            when (val item = resources.opt(i)) {
                is String -> item == "stream"
                is JSONObject -> item.optString("name") == "stream"
                else -> false
            }
        }
    }

    // A normal website is not an API. Never mark an unverified source as working.
    suspend fun validateSource(raw: String): Boolean = withContext(Dispatchers.IO) {
        val url = base(raw)?.toHttpUrlOrNull()?.newBuilder()?.addPathSegment("manifest.json")
            ?.build() ?: return@withContext false
        try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").build())
                .execute().use { response ->
                    if (!response.isSuccessful) return@withContext false
                    val source = response.body?.source() ?: return@withContext false
                    if (source.request(131_073L)) return@withContext false
                    hasStreamResource(JSONObject(source.readUtf8()))
                }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    internal val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = okhttp3.Dns.SYSTEM.lookup(hostname).also { ips ->
                    if (ips.any { it.isLoopbackAddress || it.isAnyLocalAddress || it.isSiteLocalAddress ||
                        it.isLinkLocalAddress || it.isMulticastAddress ||
                        (it.address.size == 16 && (it.address[0].toInt() and 254) == 252) })
                        throw java.net.UnknownHostException()
                }
            }).callTimeout(8, TimeUnit.SECONDS).build()
    }

    fun sources(context: Context, sites: Map<String, String>, type: String, id: String, season: Int?, episode: Int?, contentId: String? = null): List<ServerStreamSource> =
        sites.mapNotNull { (name, raw) ->
            if (raw.startsWith("page|")) return@mapNotNull WebsitePages.source(
                context, name, raw.removePrefix("page|"), type, id, season, episode, contentId)
            val url = endpoint(raw, type, id) ?: return@mapNotNull null
            val label = "Website · $name"
            ServerStreamSource(label, false) {
                withContext(Dispatchers.IO) {
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        if (!response.isSuccessful) return@withContext emptyList()
                        val body = response.body ?: return@withContext emptyList()
                        val source = body.source()
                        if (source.request(262_145L)) return@withContext emptyList()
                        val items = JSONObject(source.readUtf8()).optJSONArray("streams") ?: return@withContext emptyList()
                        (0 until minOf(items.length(), 50)).mapNotNull stream@ { i ->
                            val item = items.optJSONObject(i) ?: return@stream null
                            val link = publicUrl(item.optString("url")) ?: return@stream null
                            // Direct media only. Do not execute scripts, proxy headers or DRM hints.
                            if (link.encodedPath.substringAfterLast('.').lowercase() !in
                                setOf("mp4", "m3u8", "mpd", "mkv", "webm", "m4v")) return@stream null
                            Stream(name = item.optString("name").take(120).ifBlank { label },
                                title = item.optString("title").take(200), description = null,
                                url = link.toString(), ytId = null, infoHash = null, fileIdx = null,
                                externalUrl = null, behaviorHints = null, addonName = label, addonLogo = null)
                        }.distinctBy { it.url }
                    }
                }
            }
        }
}
