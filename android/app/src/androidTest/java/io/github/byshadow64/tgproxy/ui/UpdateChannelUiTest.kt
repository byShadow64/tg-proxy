package io.github.byshadow64.tgproxy.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.byshadow64.tgproxy.BuildConfig
import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.UpdatePhase
import io.github.byshadow64.tgproxy.UpdateUiState
import io.github.byshadow64.tgproxy.ui.theme.TgProxyTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on Stable and Dev. Channel choices only change this test's in-memory state. */
@RunWith(AndroidJUnit4::class)
class UpdateChannelUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val stable = BuildConfig.STABLE
    private val tag = if (stable) "update_dev" else "update_stable"
    private val waiting = if (stable) R.string.update_wait_for_dev else R.string.update_wait_for_stable
    private var state by mutableStateOf(UpdateUiState(phase = UpdatePhase.CURRENT))
    private val selections = mutableListOf<Boolean>()

    private fun render(settings: Boolean = true) {
        val actions = TgProxyActions(onStableChannel = { selected ->
            selections += selected
            state = state.copy(stableChannel = selected)
        })
        compose.setContent {
            TgProxyTheme {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    UpdateCard(state, actions, settings = settings)
                }
            }
        }
    }

    private fun status(id: Int) = compose.onNodeWithTag("update_status")
        .performScrollTo().assertIsDisplayed().assertTextEquals(compose.activity.getString(id))

    @Test fun switchOptsIntoTheOtherChannelThenReturnsToInstalledChannel() {
        render()
        status(R.string.update_current)
        compose.onNodeWithTag(if (stable) "update_stable" else "update_dev").assertDoesNotExist()
        val switch = compose.onNodeWithTag(tag)
        switch.performScrollTo().assertIsDisplayed().assertIsEnabled().assertIsOff()
            .assertTextContains(compose.activity.getString(if (stable) R.string.update_dev else R.string.update_stable))
        compose.runOnIdle { assertEquals(emptyList<Boolean>(), selections) }
        switch.performClick()
        compose.runOnIdle { assertEquals(listOf(!stable), selections) }
        status(waiting)
        switch.performScrollTo().assertIsOn().performClick()
        compose.runOnIdle { assertEquals(listOf(!stable, stable), selections) }
        status(R.string.update_current)
        switch.performScrollTo().assertIsOff()
    }

    @Test fun anActiveTaskOrPendingConfirmationLocksTheChannelUntilFinished() {
        state = state.copy(stableChannel = !stable)
        render()
        val switch = compose.onNodeWithTag(tag)
        for (phase in listOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING,
            UpdatePhase.INSTALLING, UpdatePhase.CONFIRM, UpdatePhase.AVAILABLE, UpdatePhase.READY)) {
            compose.runOnIdle {
                state = state.copy(phase = phase, bytes = 512, total = 1024,
                    taskActive = phase == UpdatePhase.AVAILABLE || phase == UpdatePhase.READY)
            }
            switch.performScrollTo().assertIsDisplayed().assertIsOn().assertIsNotEnabled()
                .performTouchInput { click() }
            compose.runOnIdle { assertEquals(phase.name, emptyList<Boolean>(), selections) }
        }
        compose.runOnIdle { state = state.copy(taskActive = false) }
        switch.performScrollTo().assertIsOn().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(stable), selections) }
    }

    @Test fun overviewExplainsPendingChannelWithoutExposingSettings() {
        state = state.copy(stableChannel = !stable)
        render(settings = false)
        status(waiting)
        compose.onNodeWithTag("update_stable").assertDoesNotExist()
        compose.onNodeWithTag("update_dev").assertDoesNotExist()
        compose.onNodeWithTag("update_check").assertIsEnabled()
    }
}
