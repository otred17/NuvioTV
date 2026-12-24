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

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue

// Run only on an isolated, freshly provisioned emulator.
@RunWith(AndroidJUnit4::class)
class WebsiteSourcesPersistenceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sites = linkedMapOf(
        "Fasel" to "https://web12236x.faselhdx.buzz/main",
        "Anime4Up" to "https://4l.whkz7j5.shop/",
        "WitAnime" to "https://witanime.site/",
        "Qeseh" to "https://qeseh.net/",
        "TopCinema" to "https://web6.topcinema.fan/"
    )

    private fun open() {
        compose.setContent {
            NuvioTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    WebsiteSources()
                }
            }
        }
        compose.onNodeWithText("إدارة مصادر المشاهدة").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
    }

    @Test fun saveRoots() {
        check(InstrumentationRegistry.getArguments().getString("isolated") == "true")
        val context = compose.activity.applicationContext
        check(WebsiteStreams.saved(context).isEmpty())
        open()
        for ((name,url) in sites) {
            compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(name)
            compose.onAllNodes(hasSetTextAction())[1].performTextReplacement(url)
            compose.onNodeWithText("حفظ المصدر").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) { it() }
            compose.waitForIdle()
            assertTrue(name, WebsiteStreams.saved(context).containsKey(name))
        }
        assertEquals(sites.keys, WebsiteStreams.saved(context).keys)
    }

    @Test fun restoredRoots() {
        val context = compose.activity.applicationContext
        assertEquals(sites.keys, WebsiteStreams.saved(context).keys)
        open()
        for (name in sites.keys) compose.onNodeWithText(name).assertExists()
        val sources = WebsiteStreams.sources(context, WebsiteStreams.saved(context),
            "series", "kitsu:12345:1", 1, 1, "kitsu:12345")
        assertEquals(sites.keys, sources.map { it.name }.toSet())
    }
}
