@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
package com.nuvio.tv.ui.screens.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import com.nuvio.tv.data.repository.WebsiteStreams
import kotlinx.coroutines.launch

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
            subtitle = "مصادر HTTPS متوافقة مع واجهة stream JSON العامة",
            onClick = { expanded = !expanded })
        if (expanded) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true,
                label = { Text("اسم الموقع", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            OutlinedTextField(address, { address = it.take(2048) }, singleLine = true,
                label = { Text("رابط المصدر", color = Color.White) }, textStyle = androidx.compose.ui.text.TextStyle(color = Color.White))
            SettingsActionRow(title = if (checking) "جارٍ فحص المصدر…" else "حفظ المصدر", enabled = !checking, subtitle = "استخدم مصدرًا مصرحًا به. يُرسل معرف العمل للمصدر عند البحث. الحفظ محلي فقط.",
                onClick = {
                    val url = WebsiteStreams.base(address)
                    val key = name.trim()
                    if (url == null || key.isBlank()) message = "أدخل اسمًا ورابط HTTPS عامًا"
                    else if (sites.size >= 8 && key !in sites) message = "الحد الأقصى 8 مصادر"
                    else {
                        checking = true
                        message = ""
                        scope.launch {
                            try {
                                if (WebsiteStreams.validateSource(url)) {
                                    prefs.edit().putString(key, url).apply()
                                    sites = WebsiteStreams.saved(context)
                                    message = "تم التحقق من واجهة البث وحفظ المصدر. ظهور السيرفرات يعتمد على توفر العمل."
                                    if (name.trim() == key) name = ""
                                    if (WebsiteStreams.base(address) == url) address = ""
                                } else {
                                    message = "تعذر التحقق من واجهة البث. الموقع العادي غير مدعوم؛ استخدم رابط manifest.json لمصدر مصرح به."
                                }
                            } finally {
                                checking = false
                            }
                        }
                    }
                })
            sites.forEach { (key, url) ->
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
