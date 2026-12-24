package com.nuvio.tv.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nuvio.tv.data.repository.WebsiteStreams
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Tests the actual settings composable with Android SharedPreferences, not fake stream results. */
@RunWith(AndroidJUnit4::class)
class WebsiteSourcesPersistenceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun savesFourSourcesAndRestoresAfterLeaving() {
        val context = compose.activity.applicationContext
        val prefs = WebsiteStreams.preferences(context)
        val previous = prefs.all
        val names = listOf("Fixture One", "Fixture Two", "Fixture Three", "Fixture Four")
        val visible = mutableStateOf(true)
        prefs.edit().clear().commit()
        try {
            compose.setContent {
                NuvioTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        if (visible.value) WebsiteSources()
                    }
                }
            }
            compose.onNodeWithText("إدارة مصادر المشاهدة").performClick()
            names.forEachIndexed { index, name ->
                compose.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextReplacement(name)
                compose.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextReplacement("https://example.org/fixture-${index+1}")
                compose.onNodeWithText("حفظ المصدر").performScrollTo().performClick()
            }
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            assertEquals(names.toSet(), WebsiteStreams.saved(context).keys)
            compose.runOnIdle { visible.value = true }
            compose.onNodeWithText("إدارة مصادر المشاهدة").performClick()
            names.forEach { compose.onNodeWithText(it).performScrollTo().assertExists() }
            val sources = WebsiteStreams.sources(context, WebsiteStreams.saved(context),
                "series", "kitsu:12345:1", 1, 1, "kitsu:12345")
            assertEquals(names.toSet(), sources.map { it.name }.toSet())
        } finally {
            compose.runOnIdle { visible.value = false }
            val edit = prefs.edit().clear()
            previous.forEach { (key, value) -> if (value is String) edit.putString(key, value) }
            edit.commit()
        }
    }
}
