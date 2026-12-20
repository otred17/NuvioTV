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
        if (clean.length < 3) return false
        if (arabicRegex.containsMatchIn(clean)) return false
        return latinRegex.containsMatchIn(clean)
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
                val result = sb.toString().trim()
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
