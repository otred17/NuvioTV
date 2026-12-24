@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
package com.nuvio.tv.ui.screens.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import com.nuvio.tv.data.repository.WebsiteStreams
import kotlinx.coroutines.launch
import com.nuvio.tv.data.repository.WebsitePages

@Composable
internal fun WebsiteSources() {
    val context = LocalContext.current
    val prefs = remember(context) { WebsiteStreams.preferences(context) }
    var sites by remember { mutableStateOf(WebsiteStreams.saved(context)) }
    var expanded by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    SettingsGroupCard(title = "المواقع المخصصة") {
        SettingsActionRow(title = if (expanded) "إغلاق" else "إدارة مصادر المشاهدة",
            subtitle = "${sites.size} مصادر محفوظة · رابط موقع أو صفحة عمل أو manifest.json",
            onClick = { expanded = !expanded })
        if (expanded) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true,
                label = { Text("اسم الموقع", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            OutlinedTextField(address, { address = it.take(2048) }, singleLine = true,
                label = { Text("رابط المصدر", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            SettingsActionRow(title = "حفظ المصدر", subtitle = "استخدم موقعًا مصرحًا به. قد يُرسل عنوان العمل أو معرّفه عند البحث.",
                onClick = {
                    val url = WebsitePages.normalize(address)
                    val key = name.trim()
                    if (url == null || key.isBlank() || key.startsWith("__filmr_")) message = "أدخل اسمًا ورابط HTTPS عامًا"
                    else if (sites.size >= 13 && key !in sites) message = "الحد الأقصى 13 مصدرًا"
                    else {
                        // Persist before launching network work: leaving this screen cancels its scope.
                        val initial = WebsitePages.registrationValue(url) ?: "page|$url"
                        prefs.edit().putString(key, initial).apply()
                        sites = WebsiteStreams.saved(context)
                        name = ""
                        address = ""
                        message = "تم حفظ $key. جارٍ التحقق من التوافق…"
                        scope.launch {
                            try {
                                val saved = WebsitePages.detect(url)
                                // A late response must not recreate a removed or edited source.
                                if (prefs.getString(key, null) == initial) {
                                    if (saved != null) {
                                        prefs.edit().putString(key, saved).apply()
                                        sites = WebsiteStreams.saved(context)
                                        message = if (saved.startsWith("page|")) "الموقع محفوظ؛ سيبحث التطبيق عن الروابط المتوافقة." else "مصدر البث محفوظ ومتوافق."
                                    } else {
                                        message = "الموقع محفوظ، لكن تعذر التحقق من توافقه الآن."
                                    }
                                }
                            } catch (e: WebsitePages.SourceAccessDenied) {
                                message = when (e.status) {
                                    429 -> "الموقع محفوظ، لكنه يحد عدد الطلبات. حاول لاحقًا."
                                    else -> "الموقع محفوظ، لكنه رفض الوصول (${e.status})."
                                }
                            }
                        }
                    }
                })
            sites.forEach { (key, stored) ->
                val url = stored.removePrefix("page|")
                SettingsActionRow(title = key, subtitle = url, onClick = { name = key; address = url })
                SettingsActionRow(title = "إزالة $key", subtitle = null, onClick = {
                    prefs.edit().remove(key).apply()
                    sites = WebsiteStreams.saved(context)
                })
            }
            if (message.isNotBlank()) Text(message, color = Color.White)
        }
    }
}
