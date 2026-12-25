package com.nuvio.tv.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.R
import com.nuvio.tv.core.poster.TitleArtworkSnapshot
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TitleArtworkMenuTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun continueWatchingArtworkButtonOpensTheSelectedTitleWithRemote() {
        val controller = TitleArtworkDialogController()
        var dismissed = 0
        val item = ContinueWatchingItem.InProgress(WatchProgress(
            contentId = "tt12345", contentType = "movie", name = "Fixture title",
            poster = null, backdrop = null, logo = null, videoId = "tt12345",
            season = null, episode = null, episodeTitle = null,
            position = 1000L, duration = 5000L, lastWatched = 1L
        ))
        composeRule.setContent {
            NuvioTheme {
                CompositionLocalProvider(
                    LocalTitleArtwork provides TitleArtworkSnapshot(7),
                    LocalTitleArtworkDialog provides controller
                ) {
                    ContinueWatchingOptionsDialog(item = item, onDismiss = { dismissed++ },
                        onRemove = {}, onDetails = {})
                }
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.onNodeWithText(context.getString(R.string.cw_action_go_to_details)).assertIsDisplayed()
        val button = composeRule.onNodeWithText(context.getString(R.string.title_artwork_change)).assertIsDisplayed()
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.runOnIdle {
            assertEquals(1, dismissed)
            assertEquals(7, controller.session?.profileId)
            assertEquals("tt12345", controller.session?.target?.id)
        }
    }
}
