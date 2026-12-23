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
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsGroupCard(title = "المواقع المخصصة") {
        SettingsActionRow(title = if (expanded) "إغلاق" else "إدارة مصادر المشاهدة",
            subtitle = "رابط موقع أو صفحة عمل أو مصدر manifest.json",
            onClick = { expanded = !expanded })
        if (expanded) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true,
                label = { Text("اسم الموقع", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            OutlinedTextField(address, { address = it.take(2048) }, singleLine = true,
                label = { Text("رابط المصدر", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            SettingsActionRow(title = if (checking) "جارٍ فحص المصدر…" else "حفظ المصدر", enabled = !checking, subtitle = "استخدم موقعًا مصرحًا به. قد يُرسل عنوان العمل أو معرّفه عند البحث.",
                onClick = {
                    val url = WebsitePages.normalize(address)
                    val key = name.trim()
                    if (url == null || key.isBlank()) message = "أدخل اسمًا ورابط HTTPS عامًا"
                    else if (sites.size >= 8 && key !in sites) message = "الحد الأقصى 8 مصادر"
                    else {
                        checking = true
                        message = ""
                        scope.launch {
                            try {
                                val saved = WebsitePages.detect(url)
                                if (saved != null) {
                                    prefs.edit().putString(key, saved).apply()
                                    sites = WebsiteStreams.saved(context)
                                    message = if (saved.startsWith("page|")) "حُفظ الموقع. تظهر الروابط المباشرة عند مطابقة العمل والحلقة." else "تم حفظ مصدر البث."
                                    if (name.trim() == key) name = ""
                                    if (WebsitePages.normalize(address) == url) address = ""
                                } else {
                                    message = "تعذرت قراءة الصفحة. تحقق من الرابط وأن الصفحة عامة، أو استخدم رابط صفحة العمل."
                                }
                            } catch (e: WebsitePages.SourceAccessDenied) {
                                message = when (e.status) {
                                    429 -> "الموقع يحد عدد الطلبات. حاول لاحقًا."
                                    else -> "الموقع رفض الوصول (${e.status}). لم يُحفظ كمصدر بث."
                                }
                            } finally {
                                checking = false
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
