package com.nuvio.tv.core.plugin.cloudstream

import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.domain.model.ExternalPluginEntry
import com.nuvio.tv.domain.model.ExternalRepoManifest
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ExternalRepoParser"
private const val MAX_JSON = 5L * 1024 * 1024

data class ExternalRepoParseResult(
    val name: String,
    val description: String?,
    val plugins: List<ExternalPluginEntry>,
    val failedLists: Int = 0,
    val invalidEntries: Int = 0
)

/** Unwrap CloudStream deep links, including links carrying a short code. */
internal fun unwrapExternalRepoLink(input: String): String {
    val value = input.trim()
    if (!value.startsWith("cloudstreamrepo://", ignoreCase = true)) return value
    val rest = value.substringAfter("://").trim()
    // Decode only an encoded scheme, not a normal URL's query or path.
    return if (rest.startsWith("https%3a%2f%2f", true) ||
        rest.startsWith("http%3a%2f%2f", true)) {
        runCatching { java.net.URLDecoder.decode(rest, "UTF-8") }.getOrDefault(rest)
    } else rest
}

internal fun isExternalRepoShortCode(input: String): Boolean =
    input.isNotBlank() && input.all { it.isLetterOrDigit() || it == '-' || it == '_' }

/** Normalize supported link forms without modifying ordinary URL queries. */
internal fun normalizeExternalRepoLink(input: String): String {
    var value = unwrapExternalRepoLink(input)
    if (!value.contains("://") && !isExternalRepoShortCode(value) && value.isNotBlank()) {
        value = "https://$value"
    }
    val parsed = value.toHttpUrlOrNull() ?: return value
    if (parsed.host == "github.com") {
        val parts = parsed.pathSegments
        if (parts.size >= 5 && (parts[2] == "blob" || parts[2] == "raw")) {
            return parsed.newBuilder().host("raw.githubusercontent.com")
                .removePathSegment(2).fragment(null).build().toString()
        }
    }
    return value
}

@Singleton
class ExternalRepoParser @Inject constructor(moshi: Moshi) {
    private val httpClient = OkHttpClient.Builder()
        .dns(IPv4FirstDns())
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val manifestAdapter = moshi.adapter(ExternalRepoManifest::class.java)
    private val entryAdapter = moshi.adapter(ExternalPluginEntry::class.java)
    private val jsonAdapter = moshi.adapter(Any::class.java)
    private val fetchLimit = Semaphore(4)

    private data class Document(val url: HttpUrl, val json: Any?)
    private data class PluginList(val plugins: List<ExternalPluginEntry>, val invalidEntries: Int)

    suspend fun tryParse(url: String): ExternalRepoParseResult? = withContext(Dispatchers.IO) {
        val root = fetchDocument(normalizeExternalRepoLink(url)) ?: return@withContext null
        val value = root.json
        if (value is Map<*, *> && value.containsKey("pluginLists")) {
            val manifest = try {
                manifestAdapter.fromJsonValue(value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext null
            } ?: return@withContext null
            if (manifest.pluginLists.isEmpty()) return@withContext null
            val lists = coroutineScope {
                manifest.pluginLists.distinct().map { listUrl ->
                    async {
                        val resolved = resolve(root.url, listUrl) ?: return@async null
                        val doc = fetchLimit.withPermit { fetchDocument(resolved) } ?: return@async null
                        parseEntries(doc)
                    }
                }.awaitAll()
            }
            val plugins = lists.filterNotNull().flatMap { it.plugins }.distinctBy { it.internalName }
            // An unavailable list must not be mistaken for a successful empty repository.
            if (plugins.isEmpty()) return@withContext null
            return@withContext ExternalRepoParseResult(
                manifest.name,
                manifest.description,
                plugins,
                failedLists = lists.count { it == null },
                invalidEntries = lists.filterNotNull().sumOf { it.invalidEntries }
            )
        }
        val parsed = parseEntries(root) ?: return@withContext null
        if (parsed.plugins.isEmpty()) return@withContext null
        ExternalRepoParseResult(
            root.url.pathSegments.lastOrNull()?.removeSuffix(".json")?.takeIf { it.isNotBlank() }
                ?: "External Repository",
            null,
            parsed.plugins.distinctBy { it.internalName },
            invalidEntries = parsed.invalidEntries
        )
    }

    private fun parseEntries(document: Document): PluginList? {
        val items = when (val root = document.json) {
            is List<*> -> root
            is Map<*, *> -> root["plugins"] as? List<*>
            else -> null
        } ?: return null
        val plugins = items.mapNotNull { raw ->
            try {
                val entry = entryAdapter.fromJsonValue(raw) ?: return@mapNotNull null
                if (entry.internalName.isBlank() || entry.name.isBlank()) return@mapNotNull null
                val url = resolve(document.url, entry.url) ?: return@mapNotNull null
                entry.copy(url = url, iconUrl = entry.iconUrl?.let { resolve(document.url, it) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A malformed entry does not invalidate other entries in the list.
                null
            }
        }
        return PluginList(plugins, items.size - plugins.size)
    }

    private fun resolve(base: HttpUrl, url: String): String? {
        val value = url.trim()
        if (value.isEmpty()) return null
        val resolved = base.resolve(value) ?: return null
        return normalizeExternalRepoLink(resolved.toString())
    }

    private fun fetchDocument(url: String): Document? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Nuvio/${BuildConfig.VERSION_NAME.ifBlank { "dev" }} NuvioTV/1.0")
                .header("Accept", "application/json, */*")
                .header("Cache-Control", "no-cache")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Repository HTTP ${response.code}")
                    return null
                }
                val body = response.body ?: return null
                if (body.contentLength() > MAX_JSON) return null
                val source = body.source()
                if (source.request(MAX_JSON + 1)) return null
                val content = source.readUtf8().removePrefix("\uFEFF")
                // Relative paths must use the destination of the redirect, not the initially supplied URL.
                Document(response.request.url, jsonAdapter.fromJson(content))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "Repository fetch/parse failed: ${e.javaClass.simpleName}")
            null
        }
    }
}
