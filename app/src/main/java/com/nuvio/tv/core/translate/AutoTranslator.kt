package com.nuvio.tv.core.translate

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

object AutoTranslator {
    private const val PREFS = "nuvio_auto_translate"
    private const val KEY_ENABLED = "enabled"
    var enabled by mutableStateOf(true)
        private set
    private var initialized = false

    fun ensureInit(context: Context) {
        if (!initialized) {
            enabled = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true)
            initialized = true
        }
    }

    fun setEnabled(context: Context, value: Boolean) {
        enabled = value
        initialized = true
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, value)
            .apply()
    }

    private val cache = ConcurrentHashMap<String, String>()
    private val arabicRegex = Regex("[\u0600-\u06FF]")
    private val latinRegex = Regex("[A-Za-z]")

    fun shouldTranslate(text: String): Boolean {
        if (!enabled) return false
        val clean = text.trim()
        if (clean.length < 2) return false
        return latinRegex.containsMatchIn(clean)
    }

    private fun transliterateWord(word: String): String {
        val w = word.lowercase()
        val exact = mapOf(
            "japan" to "اليابان",
            "usa" to "أمريكا",
            "uk" to "بريطانيا",
            "korea" to "كوريا",
            "china" to "الصين",
            "france" to "فرنسا",
            "germany" to "ألمانيا",
            "spain" to "إسبانيا",
            "italy" to "إيطاليا",
            "turkey" to "تركيا",
            "lol" to "لول",
            "tv" to "تلفاز",
            "ova" to "أوفا"
        )
        exact[w]?.let { return it }

        var i = 0
        val out = StringBuilder()
        while (i < w.length) {
            val two = if (i + 1 < w.length) w.substring(i, i + 2) else ""
            when {
                two == "sh" -> { out.append('ش'); i += 2 }
                two == "ch" -> { out.append("تش"); i += 2 }
                two == "th" -> { out.append('ث'); i += 2 }
                two == "ph" -> { out.append('ف'); i += 2 }
                two == "kh" -> { out.append('خ'); i += 2 }
                two == "gh" -> { out.append('غ'); i += 2 }
                two == "oo" -> { out.append('و'); i += 2 }
                two == "ee" -> { out.append('ي'); i += 2 }
                two == "ai" || two == "ay" -> { out.append('ي'); i += 2 }
                two == "ou" -> { out.append('و'); i += 2 }
                two == "ck" -> { out.append('ك'); i += 2 }
                two == "qu" -> { out.append("كو"); i += 2 }
                else -> {
                    val c = w[i]
                    val mapped = when (c) {
                        'a' -> if (i == 0) "أ" else if (i == w.lastIndex) "ا" else "ا"
                        'b' -> "ب"
                        'c' -> if (i + 1 < w.length && w[i + 1] in "eiy") "س" else "ك"
                        'd' -> "د"
                        'e' -> if (i == 0) "إ" else if (i == w.lastIndex) "" else "ي"
                        'f' -> "ف"
                        'g' -> "غ"
                        'h' -> "ه"
                        'i' -> if (i == 0) "إ" else "ي"
                        'j' -> "ج"
                        'k' -> "ك"
                        'l' -> "ل"
                        'm' -> "م"
                        'n' -> "ن"
                        'o' -> "و"
                        'p' -> "ب"
                        'q' -> "ق"
                        'r' -> "ر"
                        's' -> "س"
                        't' -> "ت"
                        'u' -> if (i == 0) "أو" else "و"
                        'v' -> "ف"
                        'w' -> "و"
                        'x' -> "كس"
                        'y' -> "ي"
                        'z' -> "ز"
                        else -> c.toString()
                    }
                    out.append(mapped)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun transliterateRemainingLatin(text: String): String {
        if (!latinRegex.containsMatchIn(text)) return text
        return Regex("[A-Za-z]+").replace(text) { m -> transliterateWord(m.value) }
    }

    suspend fun translateToArabic(text: String?): String {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty() || !shouldTranslate(clean)) return clean
        cache[clean]?.let { return it }

        return withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(clean, "UTF-8")
                val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t&q=$encoded")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val root = JSONArray(body)
                val sentences = root.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    sb.append(sentences.getJSONArray(i).getString(0))
                }
                val rawResult = sb.toString().trim()
                val result = if (rawResult.isNotEmpty()) transliterateRemainingLatin(rawResult) else transliterateRemainingLatin(clean)
                if (result.isNotEmpty()) {
                    cache[clean] = result
                    result
                } else {
                    clean
                }
            }.getOrDefault(clean)
        }
    }
}

@Composable
fun rememberTranslatedDescription(text: String): String {
    val context = androidx.compose.ui.platform.LocalContext.current
    AutoTranslator.ensureInit(context)
    val isEnabled = AutoTranslator.enabled
    if (!isEnabled) return text
    var displayed by remember(text, isEnabled) { mutableStateOf(text) }

    LaunchedEffect(text, isEnabled) {
        displayed = if (isEnabled && AutoTranslator.shouldTranslate(text)) {
            AutoTranslator.translateToArabic(text)
        } else {
            text
        }
    }
    return displayed
}
