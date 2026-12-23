@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
package com.nuvio.tv.ui.screens.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.util.concurrent.TimeUnit

internal data class WebVideo(val title: String, val link: String, val direct: Boolean)

private fun publicVideoUrl(raw: String): String? {
    val u = raw.toHttpUrlOrNull() ?: return null
    if (!u.isHttps || u.username.isNotEmpty() || u.password.isNotEmpty() ||
        u.port != 443 || u.host.endsWith(".local") || u.host.all { it.isDigit() || it == '.' } ||
        ':' in u.host || '.' !in u.host || raw.length > 4096) return null
    return u.toString()
}

internal fun readWebsite(html: String, base: String): List<WebVideo> {
    val page = Jsoup.parse(html, base)
    val root = base.toHttpUrlOrNull() ?: return emptyList()
    val found = linkedMapOf<String, WebVideo>()
    for (node in page.select("video[src], video source[src], enclosure[url], [itemprop=contentUrl], a[href]")) {
        if (found.size >= 100) break
        val raw = listOf("src", "url", "content", "href").firstNotNullOfOrNull {
            node.attr(it).trim().takeIf { value -> value.isNotEmpty() }
        } ?: continue
        val url = root.resolve(raw) ?: continue
        val link = publicVideoUrl(url.toString()) ?: continue
        val direct = url.encodedPath.substringAfterLast('.').lowercase() in
            setOf("mp4", "m3u8", "webm", "mkv", "mpd", "m4v") ||
            node.attr("type").startsWith("video/") || node.tagName() in setOf("video","source")
        if (!direct && (node.tagName() != "a" || url.host != root.host ||
                !node.hasAttr("itemprop") && node.closest("article, .movie, .video, .episode") == null)) continue
        val title = node.attr("title").ifBlank { node.text() }
            .ifBlank { node.closest("item")?.selectFirst("title")?.text().orEmpty() }
            .ifBlank { node.selectFirst("img")?.attr("alt").orEmpty() }
            .ifBlank { page.title() }.ifBlank { url.host }
        found[link] = WebVideo(title.take(120), link, direct)
    }
    return found.values.sortedByDescending { it.direct }
}

private val siteClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = okhttp3.Dns.SYSTEM.lookup(hostname).also { ips ->
                if (ips.any { it.isLoopbackAddress || it.isAnyLocalAddress || it.isSiteLocalAddress ||
                    it.isLinkLocalAddress || it.isMulticastAddress || (it.address.size == 16 &&
                    (it.address[0].toInt() and 254) == 252) }) throw java.net.UnknownHostException()
            }
        }).callTimeout(10, TimeUnit.SECONDS).build()
}

private suspend fun fetchWebsite(link: String) = withContext(Dispatchers.IO) {
    val safe = requireNotNull(publicVideoUrl(link))
    siteClient.newCall(Request.Builder().url(safe).build()).execute().use { res ->
        require(res.isSuccessful)
        val body = requireNotNull(res.body)
        val mime = body.contentType()?.toString().orEmpty().lowercase()
        require("html" in mime || "xml" in mime)
        val source = body.source()
        require(!source.request(1_048_577L))
        readWebsite(source.readUtf8(), safe)
    }
}

@Composable
internal fun WebsiteSources() {
    val context = LocalContext.current
    val play = LocalWebsitePlayer.current
    val prefs = remember(context) { context.getSharedPreferences("filmr_public_websites", 0) }
    var sites by remember { mutableStateOf(prefs.all.mapNotNull { (k,v) -> (v as? String)?.let { k to it } }.toMap()) }
    var expanded by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf(emptyList<WebVideo>()) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    fun load(url: String, save: String? = null) {
        job?.cancel()
        message = "جارٍ قراءة الموقع…"
        rows = emptyList()
        job = scope.launch {
            try {
                val items = fetchWebsite(url)
                ensureActive()
                rows = items
                message = if (items.isEmpty()) "لم أجد فيديو أو أعمالًا مدعومة في الصفحة" else "النتائج: ${items.size}"
                if (save != null && items.isNotEmpty()) {
                    prefs.edit().putString(save, url).apply()
                    sites = sites + (save to url)
                    name = ""
                    address = ""
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "تعذرت قراءة الصفحة. استخدم رابط HTTPS مباشرًا لصفحة عامة أو RSS." }
        }
    }
    SettingsGroupCard(title = "المواقع المخصصة") {
        SettingsActionRow(title = if (expanded) "إغلاق المواقع" else "إضافة موقع أو تصفّح المواقع",
            subtitle = "صفحات عامة وفيديو مباشر وخلاصات RSS", onClick = {
                expanded = !expanded
                if (!expanded) { job?.cancel(); rows = emptyList(); message = "" }
            })
        if (expanded) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true,
                label = { Text("اسم الموقع", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            OutlinedTextField(address, { address = it.take(2048) }, singleLine = true,
                label = { Text("رابط الموقع", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            SettingsActionRow(title = "فحص وحفظ", subtitle = "محلي على هذا الجهاز لجميع الملفات الشخصية. استخدم رابطًا عامًا بلا بيانات دخول.",
                onClick = {
                    val url = publicVideoUrl(address.trim())
                    if (url == null || name.isBlank() || '?' in url || '#' in url) message = "أدخل اسمًا ورابط HTTPS عامًا بلا معاملات"
                    else if (name.trim() in sites) message = "الاسم مستخدم بالفعل"
                    else load(url, name.trim())
                })
            sites.forEach { (key, url) ->
                SettingsActionRow(title = key, subtitle = url, onClick = { load(url) })
                SettingsActionRow(title = "إزالة $key", subtitle = null, onClick = {
                    job?.cancel()
                    prefs.edit().remove(key).apply()
                    sites = sites - key
                    rows = emptyList()
                    message = ""
                })
            }
            if (message.isNotBlank()) Text(message, color = Color.White)
            rows.forEach { item ->
                SettingsActionRow(title = item.title,
                    subtitle = if (item.direct) "تشغيل · " + item.link.toHttpUrlOrNull()?.host else "عرض السيرفرات",
                    onClick = { if (item.direct) play(item.link, item.title) else load(item.link) })
            }
        }
    }
}
