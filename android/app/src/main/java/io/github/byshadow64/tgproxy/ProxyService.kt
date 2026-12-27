package io.github.byshadow64.tgproxy

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import io.github.byshadow64.tgproxy.core.*
import io.github.byshadow64.tgproxy.ui.ProxyStatus
import io.github.byshadow64.tgproxy.ui.theme.AppearancePreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ProxyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operations = Mutex()
    private val generation = AtomicInteger()
    private val networkEpoch = AtomicInteger()
    private val engine = AtomicReference<ProxyEngineController?>(null)
    private var ticker: Job? = null
    @Volatile private var replySampler = ReplySampler(elapsedMillis = SystemClock::elapsedRealtime)
    private val sampleRequests = Channel<Unit>(Channel.CONFLATED)
    // onStartCommand and completion below run on Main. Ignored/duplicate commands
    // still advance Android's startId and must not keep an already stopped service alive.
    private var latestStartId = 0
    // Main-thread state. Android recreation uses a null Intent.
    private var restartRequested = false
    private var reconnectAction: PendingIntent? = null
    private var notificationNightMode = 0
    private val resumeSettings by lazy { SecureSettingsStore(this, prefsName = "tgproxy.private.running") }
    private val wakePolicy = NetworkWakePolicy(SystemClock::elapsedRealtime)
    private var networkWakeLock: PowerManager.WakeLock? = null
    private var wakeRenewedAt = 0L
    private data class PendingNetworkChange(val run: Int, val target: ProxyEngineController, val change: NetworkChange)
    private val pendingNetworkChange = AtomicReference<PendingNetworkChange?>(null)
    private val networkChanges = Channel<Unit>(Channel.CONFLATED)
    private val networkMonitor by lazy { ServiceNetworkMonitor(this) { change ->
        if (change == NetworkChange.RECONNECT_SESSIONS) networkEpoch.incrementAndGet()
        engine.get()?.let { target ->
            val next = PendingNetworkChange(generation.get(), target, change)
            // A later DNS/validation update must not hide a pending disconnect for this run.
            pendingNetworkChange.updateAndGet { previous ->
                if (previous?.run == next.run && previous.target === target &&
                    previous.change == NetworkChange.RECONNECT_SESSIONS) previous else next
            }
            networkChanges.trySend(Unit)
        }
    } }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        AppRuntime.initialize(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_LOW))
        scope.launch(Dispatchers.Main.immediate) {
            AppearancePreferences.changes.collect { refreshRunningNotification() }
        }
        scope.launch {
            AppRuntime.visibleMainActivities.map { it > 0 }.distinctUntilChanged().collect { visible ->
                if (visible) sampleRequests.trySend(Unit)
            }
        }
        scope.launch {
            for (signal in networkChanges) operations.withLock {
                val (run, target, change) = pendingNetworkChange.getAndSet(null) ?: return@withLock
                if (generation.get() != run || engine.get() !== target) return@withLock
                // Validation can recover on the same default network. Retire only
                // path-dependent registry failures, including on a soft refresh.
                AppRuntime.helperNetworkChanged()
                when (change) {
                    NetworkChange.REFRESH_ROUTES -> target.refreshRoutes()
                    NetworkChange.RECONNECT_SESSIONS -> {
                        target.networkChanged()
                        val baseline = target.snapshot()
                        withContext(Dispatchers.Main.immediate) {
                            if (generation.get() == run && engine.get() === target) {
                                val fresh = ReplySampler(baseline, SystemClock::elapsedRealtime)
                                replySampler = fresh
                                AppRuntime.metrics(baseline, fresh.sample(baseline), newNetwork = true)
                            }
                        }
                    }
                }
                sampleRequests.trySend(Unit)
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            networkMonitor.startWithRetry(unavailable = {
                AppRuntime.append(io.github.byshadow64.tgproxy.ui.LogLevel.WARNING,
                    getString(R.string.service_network_monitor_unavailable))
            })
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        if (action == ACTION_HELPER_RUNNING) {
            // Only a completed start may opt back into Android's null-intent restoration.
            if (restartRequested) return START_STICKY
            if (generation.get() == 0) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (action == ACTION_CHECK_HELPER) {
            if (restartRequested) checkSavedHelper(intent.getLongExtra(EXTRA_HELPER_OFFER, -1))
            else if (generation.get() == 0) stopSelfResult(startId)
            return if (restartRequested) START_STICKY else START_NOT_STICKY
        }
        val afterUpdate = action == ACTION_RESTORE_AFTER_UPDATE
        val restoring = intent == null || afterUpdate
        val notificationReconnect = action == ACTION_RECONNECT && intent.hasExtra(EXTRA_NOTIFICATION_SESSION)
        val reconnectSettings = if (action == ACTION_RECONNECT) {
            val requested = if (notificationReconnect) intent.getStringExtra(EXTRA_NOTIFICATION_SESSION) else AppRuntime.runningSession()
            val current = engine.get()
            val live = restartRequested && current != null && AppRuntime.canRestart(requested) &&
                current.snapshot().state == EngineState.RUNNING && engine.get() === current
            AppRuntime.reconnectSettings(requested, live)
        } else null
        // Every foreground start must be promoted promptly, even if its queued
        // request became obsolete before Android delivered it to this service.
        // The notification uses getService, like Stop. A stale tap cannot promote a new listener.
        if (action != ACTION_STOP && !notificationReconnect) {
            try {
                val message = if (AppRuntime.state.value.status == ProxyStatus.RUNNING) R.string.service_notification else R.string.ui_status_starting
                if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, notification(message), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                else startForeground(NOTIFICATION, notification(message))
            } catch (_: Exception) {
                if (afterUpdate) runCatching { ProxyUpdateResume.cancel(this) }
                restartRequested = false
                AppRuntime.failure(null); stopSelf(startId); return START_NOT_STICKY
            }
        }
        if (action == ACTION_START_HELPER) {
            if (restartRequested || engine.get() != null) return START_STICKY
            val attempt = AppRuntime.beginHelperStart(intent.getLongExtra(EXTRA_HELPER_OFFER, -1))
            if (attempt != null) {
                startWithSavedHelper(generation.incrementAndGet(), attempt)
            } else if (!AppRuntime.state.value.checkingHelper &&
                AppRuntime.state.value.status != ProxyStatus.STOPPING) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            }
            // Never restore a previous session after a process death during the probe.
            return START_NOT_STICKY
        }
        if (AppRuntime.state.value.checkingHelper && !restartRequested && action != ACTION_STOP) {
            return START_NOT_STICKY
        }
        // Stop may have been delivered after the UI queued Apply, even if a
        // different listener with the same port and secret is already running.
        val restart = if (action == ACTION_RESTART)
            AppRuntime.restartProfiles(intent.getStringExtra(EXTRA_RESTART_SESSION)) else null
        val staleRestart = action == ACTION_RESTART && restart == null
        if (!restoring && (action !in setOf(ACTION_START, ACTION_RESTART, ACTION_RECONNECT, ACTION_STOP) ||
            (action != ACTION_STOP && !AppRuntime.canStart()) || staleRestart ||
            (action == ACTION_RECONNECT && reconnectSettings == null))) {
            // Obsolete commands must not stop an earlier, still queued start.
            if (engine.get() == null && (generation.get() == 0 || AppRuntime.state.value.status !in setOf(ProxyStatus.STARTING, ProxyStatus.STOPPING))) {
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(startId)
            }
            return if (restartRequested) START_STICKY else START_NOT_STICKY
        }
        if (restartRequested && (restoring ||
                action == ACTION_START && AppRuntime.state.value.status in setOf(ProxyStatus.STARTING, ProxyStatus.RUNNING))) {
            return START_STICKY
        }
        val run = generation.incrementAndGet()
        clearReconnectAction()
        if (action == ACTION_STOP) {
            restartRequested = false
            AppRuntime.setStatus(ProxyStatus.STOPPING)
            runCatching { ProxyUpdateResume.cancel(this) }
            val stopping = engine.get()
            scope.launch { stopping?.stop() }
            scope.launch { operations.withLock {
                if (run != generation.get()) return@withLock
                stopEngine()
                runCatching { resumeSettings.clear() }
                withContext(Dispatchers.Main.immediate) { if (run == generation.get()) {
                    AppRuntime.stopped()
                    AppRuntime.append(io.github.byshadow64.tgproxy.ui.LogLevel.INFO, getString(R.string.event_stopped))
                    stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(latestStartId)
                } }
            } }
            return START_NOT_STICKY
        }
        launchEngine(run, restoring, afterUpdate, reconnectSettings, notificationReconnect, restart = restart)
        return START_STICKY
    }

    private fun startWithSavedHelper(run: Int, attempt: HelperAttempt) {
        val epoch = networkEpoch.get()
        scope.launch {
            val job = coroutineContext.job
            val cancelled = {
                !job.isActive || generation.get() != run || networkEpoch.get() != epoch ||
                    !AppRuntime.checking(attempt)
            }
            val failure = try {
                operations.withLock {
                    if (cancelled()) return@withLock
                    resumeSettings.clear()
                }
                SavedHelperProbe.verifyTelegram(checkNotNull(AppRuntime.helperConnectionProvider(attempt.enabled)),
                    checkNotNull(attempt.enabled.engine().helper), cancelled)
                null
            } catch (e: Exception) { e }
            withContext(Dispatchers.Main.immediate) {
                if (generation.get() != run) return@withContext
                if (failure == null && !cancelled()) {
                    launchEngine(generation.incrementAndGet(), false, false, null, false, attempt, epoch)
                } else {
                    if (AppRuntime.checking(attempt)) {
                        if (networkEpoch.get() != epoch) {
                            AppRuntime.helperNetworkChanged()
                            AppRuntime.cancelSavedHelper()
                            AppRuntime.showMessage(R.string.service_helper_network_changed)
                        } else if (failure != null) AppRuntime.helperCheckFailed(attempt, failure)
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(latestStartId)
                }
            }
        }
    }

    private fun checkSavedHelper(offer: Long) {
        val run = generation.get()
        val target = engine.get() ?: return
        val replies = replySampler
        val epoch = networkEpoch.get()
        val attempt = AppRuntime.beginHelperCheck(offer) ?: return
        // Keep the live listener and its network monitor free to recover while probing.
        scope.launch {
            val job = coroutineContext.job
            val cancelled = {
                !job.isActive || generation.get() != run || engine.get() !== target ||
                    networkEpoch.get() != epoch || replies !== replySampler || !AppRuntime.checking(attempt)
            }
            try {
                SavedHelperProbe.verifyTelegram(checkNotNull(AppRuntime.helperConnectionProvider(attempt.enabled)),
                    checkNotNull(attempt.enabled.engine().helper), cancelled)
                operations.withLock {
                    if (cancelled()) return@withLock
                    withContext(Dispatchers.Main.immediate) {
                        if (!restartRequested || cancelled()) return@withContext
                        // Only sample the live controller, never a pending Stop or a network handoff.
                        val stats = target.snapshot()
                        if (stats.state != EngineState.RUNNING || cancelled() ||
                            pendingNetworkChange.get()?.change == NetworkChange.RECONNECT_SESSIONS) {
                            AppRuntime.cancelSavedHelper()
                            return@withContext
                        }
                        val latest = replies.sample(stats)
                        if (latest.lastReplyAgeSeconds != null) {
                            AppRuntime.metrics(stats, latest)
                            return@withContext
                        }
                        clearReconnectAction()
                        launchEngine(generation.incrementAndGet(), false, false, null, false, attempt, epoch)
                    }
                }
            } catch (failure: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (!cancelled()) AppRuntime.helperCheckFailed(attempt, failure)
                }
            }
        }
    }

    private fun launchEngine(run: Int, restoring: Boolean, afterUpdate: Boolean, reconnectSettings: AppSettings?,
                             notificationReconnect: Boolean, attempt: HelperAttempt? = null, checkedEpoch: Int? = null,
                             restart: AppRuntime.Restart? = null, rollbackNotice: Int? = null) {
        restartRequested = true
        AppRuntime.setStatus(ProxyStatus.STARTING)
        if (notificationReconnect) updateNotification(R.string.ui_status_starting)
        scope.launch { operations.withLock {
            try {
                if (run != generation.get()) return@withLock
                stopEngine()
                val savedSettings = AppRuntime.settings()
                if (restoring) withContext(Dispatchers.Main.immediate) {
                    if (run == generation.get()) AppRuntime.setStatus(ProxyStatus.STARTING)
                }
                // Reconnect reuses the exact applied profile. Keep the existing
                // recovery record throughout, including if this process is killed.
                val replacingProfile = !restoring && reconnectSettings == null
                if (replacingProfile && attempt == null && restart == null) resumeSettings.clear()
                val settings = when {
                    afterUpdate && !ProxyUpdateResume.consume(applicationContext) -> null
                    restoring -> resumeSettings.load()
                    else -> attempt?.enabled ?: restart?.requested ?: reconnectSettings ?: savedSettings
                }
                if (run != generation.get()) return@withLock
                if (settings == null) {
                    withContext(Dispatchers.Main.immediate) { if (run == generation.get()) {
                        restartRequested = false
                        AppRuntime.stopped()
                        stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(latestStartId)
                    } }
                    return@withLock
                }
                val listener: (EngineEvent) -> Unit = { event -> if (run == generation.get()) {
                    when (event.code) {
                        EventCode.CONNECTION_OPENED, EventCode.CLIENT_READY, EventCode.CONNECTION_CLOSED ->
                            clientActivity(event, run)
                        EventCode.STOPPED -> sampleRequests.trySend(Unit)
                        else -> Unit
                    }
                    if (event.code != EventCode.CLIENT_READY) AppRuntime.event(event)
                } }
                val next = createEngine(settings, listener)
                engine.set(next)
                next.start()
                // Keep the applied profile. Saving new settings without restart must not change this listener.
                if (replacingProfile && run == generation.get()) {
                    if (attempt != null) AppRuntime.saveCheckedHelper(attempt, resumeSettings) {
                        run == generation.get() && checkedEpoch == networkEpoch.get()
                    }
                    else if (restart != null) {
                        try { resumeSettings.save(settings) }
                        catch (failure: StoreException) {
                            runCatching { resumeSettings.save(restart.working) }
                            throw failure
                        }
                    } else runCatching { resumeSettings.save(settings) }
                }
                val current = withContext(Dispatchers.Main.immediate) {
                    if (run != generation.get()) false else {
                        replySampler = ReplySampler(elapsedMillis = SystemClock::elapsedRealtime)
                        AppRuntime.running(settings)
                        if (rollbackNotice != null) AppRuntime.showMessage(rollbackNotice)
                        updateNotification(R.string.service_notification)
                        if (attempt != null && attempt.session == null) {
                            // Already in the foreground. This command never starts a listener.
                            runCatching { startService(Intent(this@ProxyService, ProxyService::class.java)
                                .setAction(ACTION_HELPER_RUNNING)) }
                        }
                        true
                    }
                }
                if (!current) { engine.compareAndSet(next, null); next.stop(); return@withLock }
                ticker?.cancel()
                ticker = scope.launch tick@ { while (isActive) {
                    // This snapshot covers earlier requests. New activity can still interrupt the idle wait.
                    sampleRequests.tryReceive()
                    val replies = replySampler
                    val stats = sampleNetwork(next, run)
                    if (stats.state == EngineState.STOPPED) {
                        onEngineStopped(run, next)
                        return@tick
                    }
                    withContext(Dispatchers.Main.immediate) {
                        // A queued snapshot must not restore observations from a previous network.
                        if (run == generation.get() && engine.get() === next && replies === replySampler &&
                            AppRuntime.state.value.status == ProxyStatus.RUNNING) AppRuntime.metrics(stats, replies.sample(stats))
                    }
                    val period = wakePolicy.sampleIntervalMs(AppRuntime.visibleMainActivities.value > 0)
                    if (period == NetworkWakePolicy.LIVE_SAMPLE_MS) delay(period)
                    // A new connection, the last close or a visible activity interrupts a quiet wait.
                    else withTimeoutOrNull(period) { sampleRequests.receive() }
                } }
            } catch (e: Exception) {
                stopEngine()
                if (restart != null) {
                    val notice = AppRuntime.rejectRestart(restart, (e as? EngineException)?.code) {
                        generation.get() == run
                    }
                    withContext(Dispatchers.Main.immediate) {
                        // Only the original Apply can recover. A second failure is terminal.
                        if (run == generation.get() && restartRequested) {
                            launchEngine(generation.incrementAndGet(), false, false, restart.working, false,
                                rollbackNotice = notice)
                        }
                    }
                    return@withLock
                }
                if (attempt?.session != null) {
                    // A failed bind or settings write gets one recovery attempt, never a loop.
                    withContext(Dispatchers.Main.immediate) {
                        if (run == generation.get() && restartRequested) {
                            AppRuntime.showMessage(R.string.service_helper_check_failed)
                            launchEngine(generation.incrementAndGet(), false, false, attempt.original, false)
                        }
                    }
                    return@withLock
                }
                if (!AppRuntime.state.value.settingsUnavailable) runCatching { resumeSettings.clear() }
                runCatching { ProxyUpdateResume.cancel(applicationContext) }
                withContext(Dispatchers.Main.immediate) { if (run == generation.get()) {
                    restartRequested = false
                    if (attempt != null && checkedEpoch != networkEpoch.get()) {
                        AppRuntime.stopped()
                        AppRuntime.showMessage(R.string.service_helper_network_changed)
                    } else if (!AppRuntime.state.value.settingsUnavailable) AppRuntime.failure((e as? EngineException)?.code)
                    stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(latestStartId)
                } }
            }
        } }
    }
    private fun onEngineStopped(run: Int, stopped: ProxyEngineController) {
        scope.launch { operations.withLock {
            if (generation.get() != run || engine.get() !== stopped) return@withLock
            stopEngine()
            runCatching { resumeSettings.clear() }
            runCatching { ProxyUpdateResume.cancel(applicationContext) }
            withContext(Dispatchers.Main.immediate) { if (generation.get() == run) {
                restartRequested = false
                AppRuntime.failure(if (stopped is RustProxyEngine) EngineFailureCode.RUST_UNAVAILABLE else null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(latestStartId)
            } }
        } }
    }
    private fun stopEngine() {
        val stopping = engine.getAndSet(null)
        ticker?.cancel(); ticker = null
        stopping?.stop()
        releaseNetworkWakeLock()
    }
    @Synchronized private fun clientActivity(event: EngineEvent, run: Int) {
        if (run != generation.get()) return
        val current = engine.get() ?: return
        when (event.code) {
            EventCode.CONNECTION_OPENED -> if (!wakePolicy.pendingClient(event.activeConnections)) return
            EventCode.CLIENT_READY -> wakePolicy.clientReady(event.activeConnections)
            EventCode.CONNECTION_CLOSED -> if (event.activeConnections != 0 || !wakePolicy.hasClients()) return
            else -> return
        }
        // Verify the live count. Another connection can arrive between the event and this callback.
        sampleNetwork(current, run)
        sampleRequests.trySend(Unit)
    }
    // Take the sample under the same lock as clientActivity. Otherwise an older,
    // idle sample can clear protection granted to a client in the meantime.
    @Synchronized private fun sampleNetwork(source: ProxyEngineController, run: Int): EngineStats {
        val stats = source.snapshot()
        if (run == generation.get() && engine.get() === source && stats.state == EngineState.RUNNING)
            updateWakeLock(stats)
        return stats
    }
    private fun updateWakeLock(stats: EngineStats) {
        if (!wakePolicy.update(stats.activeConnections, stats.bytesUp, stats.bytesDown)) {
            networkWakeLock?.let { if (it.isHeld) it.release() }; return
        }
        val lock = networkWakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TGProxy:ActiveNetwork").apply { setReferenceCounted(false) }
            .also { networkWakeLock = it }
        val now = SystemClock.elapsedRealtime()
        if (!lock.isHeld || now - wakeRenewedAt >= 30_000) {
            lock.acquire(NetworkWakePolicy.LOCK_TIMEOUT_MS); wakeRenewedAt = now
        }
    }
    @Synchronized private fun releaseNetworkWakeLock() {
        wakePolicy.reset()
        networkWakeLock?.let { if (it.isHeld) it.release() }; networkWakeLock = null; wakeRenewedAt = 0
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (notificationNightMode != (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK)) {
            refreshRunningNotification()
        }
    }
    private fun refreshRunningNotification() {
        if (restartRequested && engine.get() != null && AppRuntime.state.value.status == ProxyStatus.RUNNING) {
            updateNotification(R.string.service_notification)
        }
    }
    private fun updateNotification(message: Int) {
        try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(message)) }
        catch (_: SecurityException) { /* A revoked notification permission must not stop the listener. */ }
    }
    private fun clearReconnectAction() {
        reconnectAction?.cancel()
        reconnectAction = null
    }
    private fun notification(message: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val session = if (message == R.string.service_notification && restartRequested && engine.get() != null)
            AppRuntime.runningSession() else null
        val reconnect = session?.let {
            // Extras do not participate in PendingIntent identity. Never update an old tap to a new session.
            reconnectAction ?: PendingIntent.getService(this, 2, Intent(this, ProxyService::class.java)
                .setAction(ACTION_RECONNECT).putExtra(EXTRA_NOTIFICATION_SESSION, it),
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE).also { action -> reconnectAction = action }
        }
        notificationNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val appearance = NotificationAppearance(this)
        val compact = RemoteViews(packageName, R.layout.notification_proxy).apply {
            appearance.applyTo(this)
            // System UI may reapply the same RemoteViews after startup.
            setTextViewText(R.id.notification_title, getString(if (message == R.string.service_notification) R.string.ui_app_title else message))
            setViewVisibility(R.id.notification_reconnect, if (reconnect == null) android.view.View.GONE else android.view.View.VISIBLE)
            if (reconnect != null) setOnClickPendingIntent(R.id.notification_reconnect, reconnect)
            setTextViewText(R.id.notification_stop, getString(R.string.notification_stop_short))
            setContentDescription(R.id.notification_stop, getString(R.string.service_stop))
            setOnClickPendingIntent(R.id.notification_stop, stop)
            setOnClickPendingIntent(R.id.notification_open, open)
        }
        val expanded = compact.clone().apply {
            // Expanded notifications use the system action row with full localized labels.
            setViewVisibility(R.id.notification_reconnect, android.view.View.GONE)
            setViewVisibility(R.id.notification_stop, android.view.View.GONE)
            setTextViewText(R.id.notification_title, getString(message))
        }
        val builder = appearance.applyTo(NotificationCompat.Builder(this, CHANNEL))
            .setContentTitle(getString(R.string.ui_app_title)).setContentText(getString(message))
            .setContentIntent(open).setOngoing(true).setSilent(true)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(compact).setCustomBigContentView(expanded)
            .addAction(R.drawable.ic_proxy_notification, getString(R.string.service_stop), stop)
        if (reconnect != null) builder.addAction(R.drawable.ic_notification_reconnect, getString(R.string.connection_reconnect), reconnect)
        return builder.build()
    }
    override fun onDestroy() {
        clearReconnectAction()
        networkMonitor.stop()
        networkChanges.close()
        generation.incrementAndGet()
        stopEngine()
        if (AppRuntime.state.value.status != ProxyStatus.ERROR) AppRuntime.stopped()
        scope.cancel()
        super.onDestroy()
    }
    companion object {
        internal fun createEngine(settings: AppSettings, listener: (EngineEvent) -> Unit): ProxyEngineController {
            val backup = settings.backup?.takeIf { settings.automaticHelper }?.let {
                AppRuntime.registeredProvider(it.host)
            }
            val config = settings.engine(backup, AppRuntime::networkClass)
            // Helper configurations keep the existing pin, credential and lease implementation.
            if (!settings.helperEnabled && BuildConfig.RUST_PROXY && RustProxyEngine.isAvailable()) {
                return RustProxyEngine(config, listener)
            }
            val provider = AppRuntime.helperConnectionProvider(settings)
            return if (provider == null) ProxyEngine(config, listener) else ProxyEngine(config, provider, listener)
        }

        const val ACTION_START = "io.github.byshadow64.tgproxy.START"
        internal const val ACTION_START_HELPER = "io.github.byshadow64.tgproxy.START_HELPER"
        private const val ACTION_HELPER_RUNNING = "io.github.byshadow64.tgproxy.HELPER_RUNNING"
        internal const val ACTION_CHECK_HELPER = "io.github.byshadow64.tgproxy.CHECK_HELPER"
        internal const val EXTRA_HELPER_OFFER = "io.github.byshadow64.tgproxy.HELPER_OFFER"
        const val ACTION_RESTART = "io.github.byshadow64.tgproxy.RESTART"
        internal const val EXTRA_RESTART_SESSION = "io.github.byshadow64.tgproxy.RESTART_SESSION"
        const val ACTION_RECONNECT = "io.github.byshadow64.tgproxy.RECONNECT"
        internal const val EXTRA_NOTIFICATION_SESSION = "io.github.byshadow64.tgproxy.NOTIFICATION_SESSION"
        const val ACTION_STOP = "io.github.byshadow64.tgproxy.STOP"
        internal const val ACTION_RESTORE_AFTER_UPDATE = "io.github.byshadow64.tgproxy.RESTORE_AFTER_UPDATE"
        private const val CHANNEL = "tgproxy.connection"
        private const val NOTIFICATION = 1
    }
}
