package io.github.byshadow64.tgproxy.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.byshadow64.tgproxy.ConnectionAvailability
import io.github.byshadow64.tgproxy.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fake UI state only. The callbacks never open a socket or start a service. */
@RunWith(AndroidJUnit4::class)
class SavedHelperStartUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val saved = ProxySettingsUi(helperHost = "192.0.2.10", helperRegistryManaged = true,
        helperCertificateSha256 = "ab".repeat(32))
    private val stopped = TgProxyUiState(settings = saved, hasSavedSettings = true)

    private fun text(id: Int) = compose.activity.getString(id)

    @Test fun helperOutageOpensRoutesWithoutChangingTheRunningProfile() {
        val profile = saved.copy(helperEnabled = true)
        var state by mutableStateOf(stopped.copy(settings = profile, status = ProxyStatus.RUNNING,
            runningPort = 1443, connection = ConnectionAvailability.AVAILABLE, helperUnavailable = true))
        var changes = 0
        compose.setContent {
            TgProxyApp(state, TgProxyActions(onStop = { changes++ }, onReconnect = { changes++ },
                onSaveSettings = { changes++ }, onRestartWithSettings = { changes++ }))
        }
        compose.onNodeWithText(text(R.string.connection_helper_unavailable)).assertIsDisplayed()
        compose.onNodeWithTag("telegram_reply").assertDoesNotExist()
        compose.onNodeWithTag("proxy_action").assertIsEnabled()
        compose.onNodeWithTag("open_helper_routes").assertIsDisplayed().performClick()
        compose.onNodeWithTag("helper_toggle").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("automatic_helper").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(text(R.string.routes_ready_status)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, changes) }
        compose.onNodeWithTag("nav_0").performClick()
        compose.runOnIdle { state = state.copy(helperUnavailable = false) }
        compose.onNodeWithTag("open_helper_routes").assertDoesNotExist()
        compose.onNodeWithTag("telegram_reply").assertIsDisplayed()
    }

    @Test fun helperOutageDoesNotOverrideOfflineAutomaticStoppedOrPendingProfiles() {
        val active = stopped.copy(settings = saved.copy(helperEnabled = true), status = ProxyStatus.RUNNING,
            runningPort = 1443, connection = ConnectionAvailability.AVAILABLE, helperUnavailable = true)
        var state by mutableStateOf(active)
        compose.setContent { TgProxyApp(state, TgProxyActions()) }
        compose.onNodeWithTag("open_helper_routes").assertIsDisplayed()
        for (next in listOf(
            active.copy(connection = ConnectionAvailability.OFFLINE),
            active.copy(settings = active.settings.copy(automaticHelper = true)),
            active.copy(settings = saved), active.copy(pendingApply = true),
            active.copy(status = ProxyStatus.STOPPED, runningPort = null),
        )) {
            compose.runOnIdle { state = next }
            compose.onNodeWithTag("open_helper_routes").assertDoesNotExist()
        }
    }

    @Test
    fun automaticModeRequiresExplicitSaveAndKeepsTheBackupOptional() {
        val saves = mutableListOf<ProxySettingsUi>()
        val state = stopped.copy(settings = saved.copy(helperEnabled = true))
        compose.setContent { TgProxyApp(state, TgProxyActions(onSaveSettings = { saves += it })) }
        compose.onNodeWithTag("nav_1").performClick()
        fun field(tag: String): SemanticsNodeInteraction {
            scrollAboveRail(compose, "routes_content", tag)
            return compose.onNodeWithTag(tag)
        }
        field("automatic_helper").assertIsEnabled()
        compose.onNodeWithTag("field_backupHelperHost").assertDoesNotExist()
        field("automatic_helper").performClick()
        field("field_backupHelperHost").performTextReplacement("192.0.2.11")
        compose.runOnIdle { assertEquals(0, saves.size) }
        field("save_settings").performClick()
        compose.runOnIdle {
            assertEquals(true, saves.single().automaticHelper)
            assertEquals("192.0.2.11", saves.single().backupHelperHost)
        }
    }

    @Test
    fun stoppedHelperCheckRequiresTapAndCancelRestoresBothStarts() {
        var state by mutableStateOf(stopped)
        val calls = mutableListOf<String>()
        compose.setContent {
            TgProxyApp(state, TgProxyActions(
                onStart = { calls += "direct" },
                onStartSavedHelper = { calls += "check"; state = stopped.copy(checkingHelper = true) },
                onUseSavedHelper = { calls += "recover" },
                onCancelSavedHelper = { calls += "cancel"; state = stopped },
            ))
        }
        val overview = compose.onNodeWithTag("overview_content")
        val start = compose.onNodeWithTag("proxy_action")
        val helper = compose.onNodeWithTag("start_saved_helper")
        val cancel = compose.onNodeWithTag("cancel_saved_helper")
        overview.performScrollToIndex(1)
        start.assertIsEnabled().assertTextContains(text(R.string.ui_start))
        compose.onNodeWithText(text(R.string.connection_start_helper_body)).assertIsDisplayed()
        compose.onNodeWithTag("use_saved_helper").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<String>(), calls) }
        helper.assertIsDisplayed().assertIsEnabled().assertTextContains(text(R.string.connection_start_saved_helper)).performClick()
        compose.runOnIdle { assertEquals(listOf("check"), calls) }
        helper.assertDoesNotExist()
        start.assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.connection_helper_checking)).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(connection = ConnectionAvailability.OFFLINE) }
        overview.performScrollToIndex(2)
        cancel.assertIsEnabled().performClick()
        overview.performScrollToIndex(1)
        cancel.assertDoesNotExist()
        helper.assertIsEnabled()
        start.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("check", "cancel", "direct"), calls) }
    }

    @Test
    fun shortcutRequiresInactiveSavedRegistryProfileAndIdleOnlineScreen() {
        var state by mutableStateOf(stopped)
        compose.setContent { TgProxyApp(state, TgProxyActions()) }
        val overview = compose.onNodeWithTag("overview_content")
        val helper = compose.onNodeWithTag("start_saved_helper")
        overview.performScrollToIndex(1)
        helper.assertIsDisplayed()
        for (ineligible in listOf(
            stopped.copy(hasSavedSettings = false),
            stopped.copy(settings = saved.copy(helperEnabled = true)),
            stopped.copy(settings = saved.copy(helperRegistryManaged = false)),
            stopped.copy(settings = saved.copy(helperToken = "synthetic-token")),
            stopped.copy(settings = saved.copy(helperHost = "")),
            stopped.copy(connection = ConnectionAvailability.OFFLINE),
            stopped.copy(isSaving = true),
            stopped.copy(pairingStatus = PairingStatus.CONNECTING),
            stopped.copy(sshSetup = SshSetupUiState(phase = SshSetupPhase.READY)),
            stopped.copy(status = ProxyStatus.STARTING),
            stopped.copy(status = ProxyStatus.STOPPING),
            stopped.copy(status = ProxyStatus.ERROR),
            stopped.copy(status = ProxyStatus.RUNNING, helperRecoveryId = 29L),
        )) {
            compose.runOnIdle { state = ineligible }
            overview.performScrollToIndex(1)
            helper.assertDoesNotExist()
        }
        compose.onNodeWithTag("use_saved_helper").assertIsEnabled()
        compose.onNodeWithText(text(R.string.connection_helper_recovery_body)).assertIsDisplayed()
        compose.runOnIdle { state = stopped.copy(connection = ConnectionAvailability.AVAILABLE) }
        helper.assertIsEnabled()
    }

    @Test
    fun unsavedHelperAddressOrLocalPortHidesShortcut() {
        compose.setContent { TgProxyApp(stopped, TgProxyActions()) }
        fun edit(tag: String, value: String) {
            compose.onNodeWithTag("nav_1").performClick()
            compose.onNodeWithTag("routes_content").performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performTextReplacement(value)
            compose.onNodeWithTag("nav_0").performClick()
            compose.onNodeWithTag("overview_content").performScrollToIndex(1)
        }
        val helper = compose.onNodeWithTag("start_saved_helper")
        edit("field_pairHost", "192.0.2.11")
        helper.assertDoesNotExist()
        edit("field_pairHost", saved.helperHost)
        helper.assertIsEnabled()
        edit("field_localPort", "2443")
        helper.assertDoesNotExist()
        edit("field_localPort", saved.localPort)
        helper.assertIsEnabled()
    }

    @Test
    fun helperHelpExplainsBothChecksWithoutStartingOne() {
        var requests = 0
        compose.setContent {
            TgProxyApp(stopped, TgProxyActions(onStartSavedHelper = { requests++ }, onUseSavedHelper = { requests++ }))
        }
        compose.onNodeWithTag("nav_3").performClick()
        val help = compose.onNodeWithTag("help_content")
        help.performScrollToNode(hasTestTag("help_helper_toggle"))
        compose.onNodeWithTag("help_helper_toggle").performSemanticsAction(SemanticsActions.OnClick)
        val instructions = text(R.string.connection_saved_helper_help)
        help.performScrollToNode(hasText(instructions))
        compose.onNodeWithText(instructions).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
    }
}
