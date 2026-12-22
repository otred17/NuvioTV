package com.nuvio.tv.core.translate

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * Presentation-only translation for PUBLIC metadata (titles, synopsis, catalogue labels).
 * Never pass user input, URLs, credentials, stream identifiers, private messages or logs here.
 */
object AutoTranslator {
    private const val PREFS = "nuvio_auto_translate"
    private const val KEY_ENABLED = "enabled"
    private const val CACHE_PREFS = "nuvio_arabic_cache_v2"
    private const val MAX_CACHE = 1000
    private const val MAX_DISK_CACHE = 2000
    private const val RETRY_AFTER_MS = 60_000L

    var enabled by mutableStateOf(true)
        private set
    private var initialized = false
    @Volatile private var diskCache: SharedPreferences? = null

    fun ensureInit(context: Context) {
        if (!initialized) {
            val app = context.applicationContext
            enabled = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
            diskCache = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
            initialized = true
        }
    }

    fun setEnabled(context: Context, value: Boolean) {
        ensureInit(context)
        enabled = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, value).apply()
    }

    private val cache = object : LinkedHashMap<String, String>(MAX_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_CACHE
    }
    private val failures = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    }
    private val diskLock = Mutex()
    // Same input shares a lock; different inputs cannot create unbounded simultaneous HTTP calls.
    private val locks = Array(32) { Mutex() }
    private val networkLimit = Semaphore(3)
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val arabic = Regex("[\u0600-\u06FF\u0750-\u077F\u0870-\u089F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]")
    private val technical = Regex(
        """(?i)(?:[a-z][a-z0-9+.-]*://|www\.|\b[^\s@]+@[^\s@]+\.[a-z]{2,}|\b(?:api[_ -]?key|access[_ -]?token|password|authorization|bearer)\s*[:=]|\b[0-9a-f]{20,}\b|\b(?:tt|tmdb:|imdb:)\d+\b|\.(?:json|cs3|apk|mp4|mkv|srt|m3u8|torrent|zip)\b)"""
    )
    private val fixed = setOf(
        "TMDB", "IMDb", "Nuvio", "Nuvio TV", "Filmr", "Filmr TV", "CloudStream", "Stremio",
        "Trakt", "Simkl", "MDBList", "TorBox", "YouTube", "HDR", "HDR10", "HDR10+", "SDR",
        "Dolby Vision", "Dolby Atmos", "HEVC", "AVC", "AV1", "DTS", "AAC", "MP3", "4K", "8K",
        "ExoPlayer", "MPV", "P2P", "HTTP", "HTTPS", "URL", "API", "VPN", "DNS", "USB", "HDMI"
    ).map { it.lowercase(java.util.Locale.ROOT) }.toSet()

    private val publicLabels = mapOf(
        "japan" to "اليابان", "united states" to "الولايات المتحدة", "usa" to "الولايات المتحدة",
        "united kingdom" to "المملكة المتحدة", "uk" to "المملكة المتحدة",
        "south korea" to "كوريا الجنوبية", "korea" to "كوريا", "china" to "الصين",
        "france" to "فرنسا", "germany" to "ألمانيا", "spain" to "إسبانيا",
        "italy" to "إيطاليا", "turkey" to "تركيا", "saudi arabia" to "السعودية",
        "movies" to "أفلام", "series" to "مسلسلات", "tv shows" to "مسلسلات",
        "popular" to "الأكثر شعبية", "featured" to "مختارات",
        "movie" to "فيلم", "tv show" to "مسلسل", "self" to "بشخصيته",
        "director" to "المخرج", "writer" to "الكاتب", "creator" to "المؤلف",
        "released" to "تم الإصدار", "returning series" to "مستمر", "ended" to "مكتمل",
        "canceled" to "ملغى", "cancelled" to "ملغى", "in production" to "قيد الإنتاج",
        "english" to "الإنجليزية", "japanese" to "اليابانية", "korean" to "الكورية",
        "french" to "الفرنسية", "spanish" to "الإسبانية", "german" to "الألمانية",
        "arabic" to "العربية", "turkish" to "التركية", "trending" to "الأكثر رواجًا", "new releases" to "إصدارات جديدة",
        "top rated" to "الأعلى تقييمًا", "recently added" to "المضافة مؤخرًا"
    )

    private fun localLabel(text: String): String? = publicLabels[text.trim().lowercase(java.util.Locale.ROOT)]

    fun shouldTranslate(text: String): Boolean = enabled && isTranslatable(text)

    internal fun isTranslatable(text: String): Boolean {
        val clean = text.trim()
        if (clean.length !in 2..MAX_PUBLIC_METADATA_LENGTH || technical.containsMatchIn(clean)) return false
        if (clean.lowercase(java.util.Locale.ROOT) in fixed) return false
        val letters = clean.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        return letters.any { !arabic.matches(it.toString()) }
    }

    fun cached(text: String): String? = localLabel(text) ?: synchronized(cache) { cache[text.trim()] }

    private fun key(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest((if (arabic.containsMatchIn(text)) "mixed-v3:$text" else text).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun lookup(text: String): String? = cached(text) ?: diskCache?.getString(key(text), null)?.also {
        synchronized(cache) { cache[text] = it }
    }

    private suspend fun store(text: String, value: String) {
        synchronized(cache) { cache[text] = value }
        diskLock.withLock {
            val prefs = diskCache ?: return@withLock
            val existing = prefs.all
            val hash = key(text)
            val edit = prefs.edit()
            if (hash !in existing && existing.size >= MAX_DISK_CACHE) {
                // Bound on-disk storage; evict a batch to avoid scanning it for every insert.
                existing.keys.take(existing.size - MAX_DISK_CACHE + 100).forEach { edit.remove(it) }
            }
            edit.putString(hash, value).apply()
        }
    }

    suspend fun translateToArabic(text: String?): String {
        val original = text.orEmpty()
        val clean = original.trim()
        if (!shouldTranslate(clean)) return original
        cached(clean)?.let { return it }
        withContext(Dispatchers.IO) { lookup(clean) }?.let { return it }
        if (arabic.containsMatchIn(clean)) {
            // Translate only foreign spans; Arabic letters and existing Arabic wording are untouched.
            val output = StringBuilder()
            var start = 0
            var complete = true
            for (match in arabic.findAll(clean)) {
                if (match.range.first > start) {
                    val span = clean.substring(start, match.range.first)
                    val content = span.trim()
                    if (isTranslatable(content)) {
                        val localized = translateToArabic(content)
                        if (localized == content) complete = false
                        output.append(span.takeWhile { it.isWhitespace() }).append(localized)
                            .append(span.takeLastWhile { it.isWhitespace() })
                    } else output.append(span)
                }
                output.append(match.value)
                start = match.range.last + 1
            }
            val tail = clean.substring(start)
            val tailContent = tail.trim()
            if (isTranslatable(tailContent)) {
                val localized = translateToArabic(tailContent)
                if (localized == tailContent) complete = false
                output.append(tail.takeWhile { it.isWhitespace() }).append(localized)
                    .append(tail.takeLastWhile { it.isWhitespace() })
            } else output.append(tail)
            if (!enabled) return original
            val value = output.toString()
            if (complete) withContext(Dispatchers.IO) { store(clean, value) }
            return value
        }
        if (clean.length > MAX_TRANSLATION_REQUEST_LENGTH) {
            // Translate long biographies/descriptions in bounded requests. Each part
            // uses the normal cache, privacy checks, timeout and concurrency limit.
            // Do not cache an incomplete translation if a request fails.
            val translated = StringBuilder()
            for (part in splitPublicMetadata(clean)) {
                if (!enabled) return original
                val content = part.trim()
                if (content.isEmpty() || !isTranslatable(content)) {
                    translated.append(part)
                    continue
                }
                val localized = translateToArabic(content)
                if (localized == content) return original
                translated.append(part.takeWhile { it.isWhitespace() })
                translated.append(localized)
                translated.append(part.takeLastWhile { it.isWhitespace() })
            }
            if (!enabled) return original
            return translated.toString().also { value ->
                withContext(Dispatchers.IO) { store(clean, value) }
            }
        }
        return withContext(Dispatchers.IO) {
            val lock = locks[(clean.hashCode() and Int.MAX_VALUE) % locks.size]
            lock.withLock {
                lookup(clean)?.let { return@withLock it }
                val failedAt = synchronized(failures) { failures[clean] }
                if (failedAt != null && android.os.SystemClock.elapsedRealtime() - failedAt < RETRY_AFTER_MS) {
                    return@withLock original
                }
                val translated = try {
                    networkLimit.withPermit {
                        val url = "https://translate.googleapis.com/translate_a/single".toHttpUrl().newBuilder()
                            .addQueryParameter("client", "gtx")
                            .addQueryParameter("sl", "auto")
                            .addQueryParameter("tl", "ar")
                            .addQueryParameter("dt", "t")
                            .addQueryParameter("q", clean).build()
                        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                            if (!response.isSuccessful) return@use null
                            val sentences = JSONArray(response.body?.string() ?: return@use null).getJSONArray(0)
                            buildString {
                                for (i in 0 until sentences.length()) {
                                    append(sentences.optJSONArray(i)?.optString(0).orEmpty())
                                }
                            }.trim().takeIf { it.isNotBlank() && arabic.containsMatchIn(it) }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (translated != null) {
                    store(clean, translated)
                    synchronized(failures) { failures.remove(clean) }
                    translated
                } else {
                    synchronized(failures) { failures[clean] = android.os.SystemClock.elapsedRealtime() }
                    // Never fabricate Arabic by spelling English words phonetically.
                    original
                }
            }
        }
    }
}

@Composable
fun rememberTranslatedDescription(text: String): String {
    AutoTranslator.ensureInit(LocalContext.current)
    val isEnabled = AutoTranslator.enabled
    if (!isEnabled || !AutoTranslator.isTranslatable(text)) return text
    var displayed by remember(text, isEnabled) { mutableStateOf(AutoTranslator.cached(text) ?: text) }
    LaunchedEffect(text, isEnabled) {
        displayed = try {
            AutoTranslator.translateToArabic(text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            text
        }
    }
    return displayed
}
