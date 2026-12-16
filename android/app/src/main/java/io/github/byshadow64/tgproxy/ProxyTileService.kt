package io.github.byshadow64.tgproxy

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import io.github.byshadow64.tgproxy.ui.PairingStatus
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import io.github.byshadow64.tgproxy.ui.SshSetupPhase
import io.github.byshadow64.tgproxy.ui.TgProxyUiState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal enum class ProxyTileMode(val state: Int, val caption: Int) {
    OFF(Tile.STATE_INACTIVE, R.string.ui_status_stopped),
    ON(Tile.STATE_ACTIVE, R.string.ui_status_running),
    OPEN(Tile.STATE_INACTIVE, R.string.tile_open),
    ERROR(Tile.STATE_INACTIVE, R.string.ui_status_error),
    STARTING(Tile.STATE_UNAVAILABLE, R.string.ui_status_starting),
    STOPPING(Tile.STATE_UNAVAILABLE, R.string.ui_status_stopping),
    BUSY(Tile.STATE_UNAVAILABLE, R.string.tile_busy),
}

internal fun TgProxyUiState.tileMode(notifications: Boolean): ProxyTileMode = when {
    status == ProxyStatus.RUNNING -> ProxyTileMode.ON
    status == ProxyStatus.STOPPING -> ProxyTileMode.STOPPING
    status == ProxyStatus.ERROR -> ProxyTileMode.ERROR
    // STARTING with no profile is also the initial value before the app has run.
    status == ProxyStatus.STARTING && hasSavedSettings -> ProxyTileMode.STARTING
    isSaving || checkingHelper || pairingStatus == PairingStatus.CONNECTING ||
        sshSetup.phase in pendingSshPhases ->
        ProxyTileMode.BUSY
    !notifications || (status == ProxyStatus.STOPPED && !hasSavedSettings) -> ProxyTileMode.OPEN
    else -> ProxyTileMode.OFF
}

private val pendingSshPhases = setOf(SshSetupPhase.PROBING, SshSetupPhase.CONFIRM_HOST_KEY,
    SshSetupPhase.READY, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING)

/** System UI binds this service only while the user-added tile is visible. */
class ProxyTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null
    private var action: Job? = null

    private fun notificationsAllowed() = getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            // Opening the shade must not generate a profile, decrypt credentials or start the proxy.
            val notifications = notificationsAllowed()
            AppRuntime.state.map { it.tileMode(notifications) }.distinctUntilChanged().collect { mode ->
                val tile = qsTile ?: return@collect
                val caption = getString(mode.caption)
                tile.state = mode.state
                tile.label = getString(R.string.tile_name)
                if (Build.VERSION.SDK_INT >= 29) tile.subtitle = caption
                if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = caption
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (action?.isActive == true) return
        val before = AppRuntime.state.value
        val mode = before.tileMode(notificationsAllowed())
        if (mode.state == Tile.STATE_UNAVAILABLE) return
        val session = AppRuntime.runningSession()
        val profile = before.settings
        val click = Runnable {
            if (isLocked || action?.isActive == true) return@Runnable
            action = scope.launch {
                try {
                    // A delayed unlock must never toggle a replacement session or apply new settings.
                    when (mode) {
                        ProxyTileMode.ON -> if (AppRuntime.canRestart(session)) {
                            startService(Intent(this@ProxyTileService, ProxyService::class.java)
                                .setAction(ProxyService.ACTION_STOP))
                        }
                        ProxyTileMode.OFF -> if (AppRuntime.state.value.settings === profile) startSaved()
                        ProxyTileMode.OPEN, ProxyTileMode.ERROR -> openApp()
                        else -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Some devices require a visible activity for a foreground service start.
                    openApp()
                }
            }
        }
        if (isLocked) unlockAndRun(click) else click.run()
    }

    private suspend fun startSaved() {
        val before = AppRuntime.state.value
        if (!before.hasSavedSettings) {
            val saved = withContext(Dispatchers.IO) { SecureSettingsStore(applicationContext).containsProfile() }
            if (isLocked || AppRuntime.state.value.settings !== before.settings) return
            if (!saved) return openApp()
            AppRuntime.initialize(this)
            AppRuntime.settings()
        }
        val current = AppRuntime.state.value
        if (isLocked || current.status != ProxyStatus.STOPPED || !AppRuntime.canStart()) return
        if (current.tileMode(notificationsAllowed()) != ProxyTileMode.OFF) return openApp()
        ContextCompat.startForegroundService(this, Intent(this, ProxyService::class.java)
            .setAction(ProxyService.ACTION_START))
    }

    private fun openApp() {
        if (isLocked) return
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            val activity = PendingIntentActivityWrapper(this, 3701, intent, 0, /* isMutable = */ false)
            TileServiceCompat.startActivityAndCollapse(this, activity)
        } catch (_: RuntimeException) {
            // System UI may have disconnected during unlock. Do not retry a stale tap.
        }
    }
}
