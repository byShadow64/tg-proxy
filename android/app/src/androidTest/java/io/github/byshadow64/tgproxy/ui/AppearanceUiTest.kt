package io.github.byshadow64.tgproxy.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.ui.theme.Appearance
import io.github.byshadow64.tgproxy.ui.theme.GlassStyle
import io.github.byshadow64.tgproxy.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppearanceUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun option(tag: String) = compose.onNodeWithTag("appearance_$tag")

    @Test fun previewIsIndependentAndNeverChangesRunningProxyOrSavesOnCancel() {
        var saved by mutableStateOf(Appearance())
        var saves = 0
        var serviceCalls = 0
        val actions = TgProxyActions(onStop = { serviceCalls++ }, onReconnect = { serviceCalls++ },
            onRestartWithSettings = { serviceCalls++ }, onSaveSettings = { serviceCalls++ })
        val state = TgProxyUiState(status = ProxyStatus.RUNNING, runningPort = 1443)
        compose.setContent {
            TgProxyApp(state, actions, appearance = saved) {
                saved = it
                saves++
                true
            }
        }
        option("open").assertIsDisplayed().performClick()
        option("theme_system").assertIsSelected()
        option("style_emerald").assertIsSelected()
        option("icon_emerald").assertIsSelected()
        option("style_pearl").performScrollTo().performClick()
        option("style_pearl").assertIsSelected()
        option("icon_emerald").assertIsSelected()
        option("cancel").performClick()
        compose.runOnIdle { assertEquals(0, saves) }

        option("open").performClick()
        option("style_emerald").assertIsSelected()
        option("theme_dark").performScrollTo().performClick()
        option("style_sapphire").performScrollTo().performClick()
        option("icon_amber").performScrollTo().performClick()
        option("style_sapphire").assertIsSelected()
        option("theme_dark").assertIsSelected()
        option("done").assertIsDisplayed().performClick()
        option("dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, saves)
            assertEquals(Appearance(ThemeMode.DARK, GlassStyle.SAPPHIRE, GlassStyle.AMBER), saved)
            assertEquals(0, serviceCalls)
        }
        option("open").performClick()
        option("icon_amber").assertIsSelected()
        option("reset").performClick()
        option("theme_system").assertIsSelected()
        option("style_emerald").assertIsSelected()
        option("icon_emerald").assertIsSelected()
        option("cancel").performClick()
        compose.runOnIdle { assertEquals(1, saves) }
    }

    @Test fun rejectedIconChangeKeepsDraftAndAllowsRetry() {
        var attempts = 0
        compose.setContent {
            TgProxyApp(TgProxyUiState(), TgProxyActions()) { ++attempts > 1 }
        }
        option("open").performClick()
        option("icon_pearl").performScrollTo().performClick()
        option("done").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.appearance_icon_error)).assertIsDisplayed()
        option("icon_pearl").assertIsSelected()
        option("done").performClick()
        option("dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, attempts) }
    }
}
