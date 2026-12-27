package io.github.byshadow64.tgproxy

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.net.Uri
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.byshadow64.tgproxy.ui.TgProxyActions
import io.github.byshadow64.tgproxy.ui.TgProxyApp
import io.github.byshadow64.tgproxy.ui.TelegramProxyLink
import io.github.byshadow64.tgproxy.ui.TelegramPrompt
import io.github.byshadow64.tgproxy.ui.HelperIpLink
import io.github.byshadow64.tgproxy.ui.ProxyLinkParser
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences

class MainActivity : ComponentActivity() {
    private val connectionMonitor by lazy { ConnectionMonitor(this) }
    private val foregroundCommands by lazy { ViewModelProvider(this)[ForegroundCommandViewModel::class.java].pending }
    private var updatesRequest by mutableStateOf(0)
    private var incomingHelperLink by mutableStateOf<HelperIpLink?>(null)
    private class ProxyLinkHandoff(val uri: Uri, val prompt: TelegramPrompt)
    private var outgoingProxyLink by mutableStateOf<ProxyLinkHandoff?>(null)
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        foregroundCommands.permissionReturned()
        resumeForegroundCommand()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        AppRuntime.initialize(this)
        UpdateManager.initialize(this)
        if (UpdatePolicy.isLauncherStart(intent.action, intent.hasCategory(Intent.CATEGORY_LAUNCHER), savedInstanceState != null)) {
            UpdateManager.startup()
        }
        acceptLaunchIntent(intent)
        setContent {
            val preferences = remember { AppearancePreferences.from(this) }
            var appearance by remember { mutableStateOf(preferences.read(LauncherIcons.current(this))) }
            val dark = appearance.theme.isDark(isSystemInDarkTheme())
            LaunchedEffect(dark) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val updateState = UpdateManager.state.collectAsStateWithLifecycle().value
            val connection = connectionMonitor.state.collectAsStateWithLifecycle().value
            LaunchedEffect(updateState.phase) {
                if (updateState.phase == UpdatePhase.CONFIRM && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) openUpdateInstaller(automatic = true)
            }
            val state = AppRuntime.state.collectAsStateWithLifecycle().value.copy(
                incomingHelperLink = incomingHelperLink, telegramPrompt = outgoingProxyLink?.prompt,
                update = updateState, connection = connection,
            )
            TgProxyApp(state, TgProxyActions(
                onRetrySettings = AppRuntime::retrySettings,
                onUpdateSavedHelper = AppRuntime::openSavedHelperUpdate,
                onRetrySshVerification = AppRuntime::retrySshVerification,
                onCheckConnection = { AppRuntime.checkConnection(connectionMonitor.state.value) },
                onFeedbackConsumed = { AppRuntime.consumeFeedback(it) },
                onCheckUpdate = { UpdateManager.check() },
                onStableChannel = UpdateManager::selectChannel,
                onDownloadUpdate = { UpdateManager.download() },
                onCancelUpdate = { UpdateManager.cancel() },
                onInstallUpdate = { openUpdateInstaller() },
                onUpdateOptions = { auto, wifi -> UpdateManager.options(auto, wifi) },
                onStart = { requestStart(ProxyService.ACTION_START) },
                onStartSavedHelper = ::startSavedHelper,
                onUseSavedHelper = { offer ->
                    if (connectionMonitor.state.value != ConnectionAvailability.OFFLINE &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        try {
                            startService(Intent(this, ProxyService::class.java)
                                .setAction(ProxyService.ACTION_CHECK_HELPER)
                                .putExtra(ProxyService.EXTRA_HELPER_OFFER, offer))
                        } catch (_: Exception) { AppRuntime.showMessage(R.string.service_helper_check_failed) }
                    }
                },
                onCancelSavedHelper = AppRuntime::cancelSavedHelper,
                onReconnect = {
                    if (AppRuntime.state.value.status == io.github.byshadow64.tgproxy.ui.ProxyStatus.RUNNING)
                        requestStart(ProxyService.ACTION_RECONNECT)
                },
                onStop = { launchService(ProxyService.ACTION_STOP) },
                onOpenTelegram = { openTelegram() },
                onCopyTelegramLink = { copyTelegramLink() },
                onOpenTelegramApp = ::openTelegramApp,
                onSetupTelegramAgain = ::setupTelegramAgain,
                onConfirmProxyLinkHandoff = { confirmProxyLinkHandoff() },
                onCancelProxyLinkHandoff = { outgoingProxyLink = null },
                onSaveSettings = { AppRuntime.save(it) },
                onConnectHelperIp = { host -> requestForegroundPermission(ForegroundCommand.ConnectHelper(host)) },
                onCancelHelperConnect = { AppRuntime.cancelHelperConnect() },
                onOpenImportedTelegramProxy = { openImportedTelegramProxy(it) },
                onOpenNotificationSettings = { openNotificationSettings() },
                onOpenBatterySettings = { openAppSettings() },
                onConsumeIncomingHelperLink = { incomingHelperLink = null },
                onCopyHelperLink = { link ->
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("TG Proxy Helper", link.uri))
                    AppRuntime.showMessage(R.string.link_copied)
                },
                onProbeHelperSsh = { host, port, user -> requestForegroundPermission(ForegroundCommand.ProbeSsh(host, port, user)) },
                onConfirmHelperSshKey = { AppRuntime.confirmHelperSshKey() },
                onDeployHelperSsh = { password, registered, upgrade -> AppRuntime.deployHelperSsh(password, registered, upgrade) },
                onCancelHelperSsh = { AppRuntime.cancelHelperSsh() },
                onResetHelperSsh = { AppRuntime.resetHelperSsh() },
                onRestartWithSettings = { ui ->
                    val session = AppRuntime.runningSession()
                    AppRuntime.save(ui) { restartSavedSession(session) }
                },
                onClearJournal = { AppRuntime.clearJournal() },
                onCopyJournal = {
                    val clipboard = getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("TG Proxy", AppRuntime.journalReport()))
                    AppRuntime.showMessage(R.string.service_report_copied)
                },
            ), updatesRequest, appearance) { next ->
                if (appearance.icon != next.icon && !LauncherIcons.apply(this, next.icon.id)) {
                    false
                } else {
                    if (appearance != next) {
                        preferences.save(next)
                        appearance = next
                    }
                    true
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptLaunchIntent(intent)
    }
    override fun onResume() {
        super.onResume()
        if (UpdateManager.state.value.phase == UpdatePhase.CONFIRM) openUpdateInstaller(automatic = true)
    }
    private fun acceptLaunchIntent(request: Intent?) {
        if (request?.action == Intent.ACTION_VIEW) {
            // External senders may repeat a private link in extras, ClipData or a
            // selector. Retain no part of that payload, even when parsing fails.
            // A singleTop delivery must not replace the original launcher intent.
            if (intent.action == Intent.ACTION_VIEW) {
                setIntent(Intent(Intent.ACTION_VIEW).setComponent(componentName))
            }
            val parsed = request.dataString?.let { value ->
                try { ProxyLinkParser.parse(value) } catch (_: IllegalArgumentException) { null }
            }
            if (parsed is HelperIpLink) {
                outgoingProxyLink = null
                incomingHelperLink = parsed
            }
            return
        }
        if (request?.getBooleanExtra("show_updates", false) == true) {
            updatesRequest++
            request.removeExtra("show_updates")
        }
    }
    override fun onStart() {
        super.onStart()
        AppRuntime.mainActivityStarted()
        connectionMonitor.start()
        resumeForegroundCommand()
    }
    override fun onStop() {
        AppRuntime.mainActivityStopped()
        outgoingProxyLink = null
        connectionMonitor.stop()
        super.onStop()
    }
    private fun openUpdateInstaller(automatic: Boolean = false) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (UpdateManager.state.value.phase == UpdatePhase.CONFIRM) {
            val next = UpdateManager.confirmationForLaunch(automatic) ?: return
            try { startActivity(next) } catch (_: Exception) { UpdateManager.confirmationUnavailable() }
        } else if (!packageManager.canRequestPackageInstalls()) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
            catch (_: Exception) { UpdateManager.confirmationUnavailable() }
        } else UpdateManager.install()
    }
    private fun restartSavedSession(session: String?) {
        if (AppRuntime.canRestart(session) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            requestStart(ProxyService.ACTION_RESTART, session)
        else AppRuntime.showMessage(R.string.service_saved_restart)
    }
    internal fun startSavedHelper() {
        if (connectionMonitor.state.value == ConnectionAvailability.OFFLINE ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val ticket = AppRuntime.prepareHelperStart() ?: return
        requestForegroundPermission(ForegroundCommand.Start(ProxyService.ACTION_START_HELPER, helperTicket = ticket))
    }
    private fun requestStart(action: String, restartSession: String? = null) {
        if (!AppRuntime.canStart()) return
        requestForegroundPermission(ForegroundCommand.Start(action, restartSession))
    }
    private fun requestForegroundPermission(command: ForegroundCommand) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            if (foregroundCommands.request(command)) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) executeForegroundCommand(command)
    }
    private fun resumeForegroundCommand() {
        foregroundCommands.take(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))?.let(::executeForegroundCommand)
    }
    private fun executeForegroundCommand(command: ForegroundCommand) {
        when (command) {
            is ForegroundCommand.Start -> if (AppRuntime.canStart() &&
                (command.action != ProxyService.ACTION_RESTART || AppRuntime.canRestart(command.restartSession))) {
                launchService(command.action, command.restartSession, command.helperTicket)
            }
            is ForegroundCommand.ConnectHelper -> AppRuntime.connectHelperIp(command.host)
            is ForegroundCommand.ProbeSsh -> AppRuntime.probeHelperSsh(command.host, command.port, command.user)
        }
    }
    private fun launchService(action: String, restartSession: String? = null, helperTicket: Long? = null) {
        try {
            val intent = Intent(this, ProxyService::class.java).setAction(action)
            if (restartSession != null) intent.putExtra(ProxyService.EXTRA_RESTART_SESSION, restartSession)
            if (helperTicket != null) intent.putExtra(ProxyService.EXTRA_HELPER_OFFER, helperTicket)
            if (action == ProxyService.ACTION_STOP) startService(intent) else ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) { AppRuntime.showMessage(R.string.service_start_error) }
    }
    internal fun openTelegram() {
        val uri = AppRuntime.telegramUri() ?: run { AppRuntime.showMessage(R.string.service_start_first); return }
        val port = checkNotNull(uri.getQueryParameter("port")).toInt()
        val state = AppRuntime.state.value
        // Existing installations and clients configured by copying the link have no chooser receipt.
        val inUse = state.runningPort == port && state.connectionCheck == null &&
            state.metrics.activeConnections > 0 && state.metrics.quality.lastReplyAgeSeconds != null
        val known = TelegramLinkSelected.known(this, port)
        if (inUse && !known) TelegramLinkSelected.remember(this, port)
        outgoingProxyLink = ProxyLinkHandoff(uri, TelegramPrompt(port, offerReuse = known || inUse))
    }
    private fun openTelegramApp() {
        if (outgoingProxyLink?.prompt?.offerReuse != true) return
        outgoingProxyLink = null
        try {
            val launch = telegramLaunchIntent()
            if (launch != null) startActivity(launch) else AppRuntime.showMessage(R.string.service_telegram_missing)
        } catch (_: Exception) { AppRuntime.showMessage(R.string.service_telegram_missing) }
    }
    private fun setupTelegramAgain() {
        val handoff = outgoingProxyLink ?: return
        if (!handoff.prompt.offerReuse) return
        outgoingProxyLink = ProxyLinkHandoff(handoff.uri, handoff.prompt.copy(offerReuse = false))
    }
    internal fun copyTelegramLink() {
        val uri = AppRuntime.telegramUri(web = true) ?: run { AppRuntime.showMessage(R.string.service_start_first); return }
        val clip = ClipData.newPlainText("TG Proxy", uri.toString())
        // The connection link contains this phone's local proxy secret. Suppress
        // clipboard previews on Android versions that support this standard flag.
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        AppRuntime.showMessage(R.string.link_proxy_copied)
    }
    private fun openImportedTelegramProxy(link: TelegramProxyLink) {
        if (link.isLoopback) { openTelegram(); return }
        outgoingProxyLink = ProxyLinkHandoff(Uri.parse(link.uri), TelegramPrompt())
    }
    private fun openNotificationSettings() {
        try { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
        catch (_: Exception) { openAppSettings() }
    }
    private fun openAppSettings() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        catch (_: Exception) { /* OEM settings may be unavailable; do not request an automatic exemption. */ }
    }
    private fun confirmProxyLinkHandoff() {
        val handoff = outgoingProxyLink ?: return
        if (handoff.prompt.offerReuse) return
        outgoingProxyLink = null
        val port = handoff.prompt.localPort
        if (port != null && AppRuntime.telegramUri() != handoff.uri) {
            AppRuntime.showMessage(R.string.link_handoff_changed)
            return
        }
        val request = Intent(Intent.ACTION_VIEW, handoff.uri).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            val title = getString(R.string.ui_open_telegram)
            val chooser = if (port == null) Intent.createChooser(request, title)
                else Intent.createChooser(request, title, TelegramLinkSelected.callback(this, port))
            startActivity(chooser)
        } catch (_: Exception) { AppRuntime.showMessage(R.string.service_telegram_missing) }
    }
}
